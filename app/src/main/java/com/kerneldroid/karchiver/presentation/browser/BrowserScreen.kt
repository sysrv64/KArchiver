@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalFoundationApi::class
)

package com.kerneldroid.karchiver.presentation.browser

import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.rememberPagerState
import com.kerneldroid.karchiver.presentation.components.StableAlertDialog as AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SuggestionChip
import com.kerneldroid.karchiver.data.BrowserQuickFilter
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key as composeKey
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.lowspace.PendingLowSpaceJob
import com.kerneldroid.karchiver.data.lowspace.QuarantinedLowSpaceJob
import com.kerneldroid.karchiver.data.lowspace.MoltSfxSelection
import com.kerneldroid.karchiver.data.lowspace.isMoltSfxName
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.FormatRegistry
import com.kerneldroid.karchiver.data.archive.TaskStatus
import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.presentation.LocalQuoteCopyPath
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.CreateFabMenu
import com.kerneldroid.karchiver.presentation.components.CreateKind
import com.kerneldroid.karchiver.presentation.components.DismissibleSnackbarHost
import com.kerneldroid.karchiver.presentation.components.Icon
import com.kerneldroid.karchiver.presentation.components.RoundedTopScaffold
import com.kerneldroid.karchiver.presentation.components.ScrollTopButton
import com.kerneldroid.karchiver.presentation.components.horizontalEdgeFade
import com.kerneldroid.karchiver.presentation.components.SearchableTopBar
import com.kerneldroid.karchiver.presentation.components.rememberAdaptiveLayoutInfo
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import com.kerneldroid.karchiver.ui.theme.LocalMicroAnimationsEnabled
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

internal const val SwipeSpacesHostTag = "browser-swipe-spaces"
internal const val BrowserChipsTag = "browser-chips"
private const val SCROLL_TOP_JUMP_THRESHOLD = 12
private val FabMenuEdgeInset = 16.dp

/** Keep the last settled browse listing independently for each physical pane.
 * Search results are not observations of the ordinary folder's contents. */
@Composable
private fun rememberQuickChipsForPane(pane: BrowserUiState?): Boolean {
    var previouslyVisible by remember { mutableStateOf(false) }
    val visible = pane?.let {
        browserQuickChipsVisible(
            hasItems = it.items.isNotEmpty(),
            hasQuickFilter = it.quickFilter != null,
            hasAccessIssue = it.accessIssue != null,
            loading = it.isLoading,
            previouslyVisible = previouslyVisible
        )
    } ?: false
    SideEffect {
        if (pane == null || (!pane.isLoading && pane.query.isBlank())) {
            previouslyVisible = visible
        }
    }
    return visible
}

@Composable
private fun rememberPaneChipTransition(mode: Int, motion: Boolean) =
    updateTransition(mode, label = "browserChipStrip").also { transition ->
        // Keep the transition alive outside the lazy header.
        transition.animateFloat(
            transitionSpec = { if (motion) tween(BROWSER_EMPTY_MOTION_MILLIS) else snap() },
            label = "browserChipRetention"
        ) { if (it == BROWSER_CHIP_MODE_HIDDEN) 0f else 1f }
    }

@Composable
fun BrowserScreen(
    vm: BrowserViewModel,
    confirmDelete: Boolean = true,
    autoRefresh: Boolean = false,
    translucentFab: Boolean = false,
    equalShapes: Boolean = false,
    saveIncomingArchives: Boolean = false,
    smartBrowserScroll: Boolean = true,
    dualMode: Boolean = false,
    externalFile: File? = null,
    onExternalHandled: () -> Unit = {},
    moltRecoveryRequest: PendingLowSpaceJob? = null,
    moltSavedRecoveryRequest: QuarantinedLowSpaceJob? = null,
    onMoltRecoveryHandled: () -> Unit = {},
    barLifted: Boolean,

    showMenuButton: Boolean = true,
    onOpenDrawer: () -> Unit
) {
    val quoteCopyPath = LocalQuoteCopyPath.current
    val render by vm.browserRenderState.collectAsStateWithLifecycle(
        initialValue = vm.browserRenderSnapshot()
    )
    val state = render.state
    val pair = render.presentedPair
    val refreshing by vm.refreshing.collectAsStateWithLifecycle()
    LaunchedEffect(dualMode) { vm.setDualModeEnabled(dualMode) }
    // Preference key is deliberately kept for installations upgrading from
    // Dual Mode. A single full-width page owns all interactive browser UI.
    val spacesEnabled = dualMode && pair.inactive != null
    val pagerState = rememberPagerState(initialPage = pair.active.ordinal, pageCount = { 2 })
    var pagerInitialized by remember(pagerState, spacesEnabled) { mutableStateOf(false) }
    val pagerOwnsActivePage = !spacesEnabled ||
        (pagerInitialized && !pagerState.isScrollInProgress && pagerState.settledPage == pair.active.ordinal)
    val toolbarPane = pair.active
    // The animation outlives the pane-keyed toolbar subtree. A cancelled
    // swipe never changes the indicator because only committed ownership does.
    val positionFraction = animateFloatAsState(
        targetValue = if (toolbarPane == BrowserPane.B) 1f else 0f,
        animationSpec = if (LocalMicroAnimationsEnabled.current && KArchiverMotion.enabled) {
            tween(120)
        } else snap(),
        label = "swipeSpacePosition"
    )
    val spacePosition: (@Composable () -> Unit)? = if (spacesEnabled) {
        { SwipeSpacePosition(toolbarPane.ordinal + 1, positionFraction.value) }
    } else null
    val toolbarState = state
    val folderSize by vm.folderSize.collectAsStateWithLifecycle()
    var pullFingerHeld by remember(state.currentDir, pair.active) { mutableStateOf(false) }
    var measurementStartedByDrag by remember(state.currentDir, pair.active) { mutableStateOf(false) }
    val tasks by vm.tasks.collectAsStateWithLifecycle()
    val activeTaskCount by vm.activeTaskCount.collectAsStateWithLifecycle()
    val progressTaskId by vm.progressTaskId.collectAsStateWithLifecycle()
    val activeOp = tasks.firstOrNull { it.id == progressTaskId }
    val dialogVisible = progressTaskId != null
    val runningTask = tasks.firstOrNull { it.status == TaskStatus.RUNNING }
    val conflict by vm.conflict.collectAsStateWithLifecycle()
    val verifyActive by vm.verifyActive.collectAsStateWithLifecycle()
    val preview by vm.preview.collectAsStateWithLifecycle()
    val verify by vm.verify.collectAsStateWithLifecycle()
    val volumes by vm.volumes.collectAsStateWithLifecycle()
    LaunchedEffect(volumes, spacesEnabled) {
        if (spacesEnabled) vm.refreshInactivePane()
    }
    val grantRequest by vm.grantRequest.collectAsStateWithLifecycle()
    val defaultCompressFormat by vm.defaultCompressFormat.collectAsStateWithLifecycle()
    val searchHistory by vm.searchHistory.collectAsStateWithLifecycle()
    val haptics = LocalHapticFeedback.current
    val context = LocalContext.current
    val resources = LocalResources.current
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    var showVolumePicker by rememberSaveable { mutableStateOf(false) }
    var grantTarget by remember { mutableStateOf<AppVolume?>(null) }
    val treePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        val target = grantTarget
        grantTarget = null
        if (uri != null && target != null) {
            scope.launch {
                vm.onTreeGranted(uri, target.id)
                snackbar.showSnackbar(resources.getString(R.string.browser_access_granted, target.label))
            }
        }
    }

    LaunchedEffect(grantRequest) {
        val requested = grantRequest ?: return@LaunchedEffect
        val res = snackbar.showSnackbar(
            resources.getString(R.string.browser_direct_access_failed, requested.label),
            actionLabel = resources.getString(R.string.browser_grant_access)
        )
        if (res == SnackbarResult.ActionPerformed) {
            grantTarget = requested
            treePicker.launch(null)
        }
        vm.dismissGrantRequest()
    }

    LifecycleResumeEffect(autoRefresh, state.currentDir) {
        if (autoRefresh) vm.startWatching()
        onPauseOrDispose { vm.stopWatching() }
    }

    val aSearchActive = rememberSaveable { mutableStateOf(false) }
    val bSearchActive = rememberSaveable { mutableStateOf(false) }
    fun paneSearch(pane: BrowserPane) = if (pane == BrowserPane.A) aSearchActive else bSearchActive
    var searchActive by paneSearch(pair.active)
    val toolbarSearchActive = searchActive
    var focusSearchOnOpen by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(spacesEnabled) {
        // Disabling Swipe Spaces discards only the hidden space. The visible
        // directory and its ordinary controls stay exactly where they were.
        if (!spacesEnabled) {
            paneSearch(pair.active.other()).value = false
        }
    }
    var flashingFileRevision by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(state.fileReveal?.revision) {
        if (state.fileReveal?.pending == true) searchActive = false
    }
    var showSortSheet by rememberSaveable { mutableStateOf(false) }
    var showCompressDialog by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showOverflow by remember { mutableStateOf(false) }
    var propsFile by remember { mutableStateOf<File?>(null) }
    var renameFile by remember { mutableStateOf<File?>(null) }
    var showBatchRename by remember { mutableStateOf(false) }
    var openWithFile by remember { mutableStateOf<File?>(null) }
    var openWithOriginalFile by remember { mutableStateOf<File?>(null) }
    var openWithApps by remember { mutableStateOf<List<ResolveInfo>>(emptyList()) }
    // Preserve a regular dialog after Activity recreation. Recovery and SFX
    // authorizations are transient proofs and must never be saved as a plain path.
    var regularExtract by rememberSaveable { mutableStateOf<File?>(null) }
    var specialExtract by remember { mutableStateOf<File?>(null) }
    val pendingExtract = specialExtract ?: regularExtract
    var pendingMoltRecovery by remember { mutableStateOf<PendingLowSpaceJob?>(null) }
    var pendingMoltSavedRecovery by remember { mutableStateOf<QuarantinedLowSpaceJob?>(null) }
    var pendingMoltSfx by remember { mutableStateOf<MoltSfxSelection?>(null) }
    var sfxProbeRequest by remember { mutableStateOf<File?>(null) }
    val forcedProviders by vm.forcedSaf.collectAsStateWithLifecycle()
    fun showExtract(
        file: File?, recovery: PendingLowSpaceJob? = null, sfx: MoltSfxSelection? = null,
        savedRecovery: QuarantinedLowSpaceJob? = null
    ) {
        sfxProbeRequest = null
        pendingMoltRecovery = recovery
        pendingMoltSavedRecovery = savedRecovery
        pendingMoltSfx = sfx
        val hasTransientProof = recovery != null || savedRecovery != null || sfx != null
        regularExtract = file.takeUnless { hasTransientProof }
        specialExtract = file.takeIf { hasTransientProof }
    }
    LaunchedEffect(sfxProbeRequest, state.currentDir, state.selected, volumes, forcedProviders) {
        val requested = sfxProbeRequest ?: return@LaunchedEffect
        if (state.selected != setOf(requested.absolutePath)) {
            sfxProbeRequest = null
            return@LaunchedEffect
        }
        val proof = probeBrowserMoltSfx(requested, volumes, forcedProviders)
        if (sfxProbeRequest != requested || vm.state.value.selected != setOf(requested.absolutePath)) return@LaunchedEffect
        sfxProbeRequest = null
        if (proof == null) {
            scope.launch { snackbar.showSnackbar(resources.getString(R.string.low_space_zip_sfx_not_supported)) }
        } else {
            vm.clearSelection()
            showExtract(proof.archive, sfx = proof)
        }
    }
    if (sfxProbeRequest != null) {
        AlertDialog(
            onDismissRequest = { sfxProbeRequest = null },
            title = { Text(stringResource(R.string.low_space_zip_inspect_sfx)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.low_space_zip_sfx_scanning))
                    LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                TextButton(onClick = { sfxProbeRequest = null }) { Text(stringResource(R.string.action_cancel)) }
            }
        )
    }
    LaunchedEffect(moltRecoveryRequest, moltSavedRecoveryRequest) {
        val saved = moltSavedRecoveryRequest
        val job = saved?.job ?: moltRecoveryRequest ?: return@LaunchedEffect
        vm.closePreview()
        vm.closeVerify()
        vm.clearSelection()
        showExtract(File(job.archivePath), recovery = if (saved == null) job else null, savedRecovery = saved)
        onMoltRecoveryHandled()
    }
    var pendingBatchExtract by remember { mutableStateOf<List<File>>(emptyList()) }
    var createKind by remember { mutableStateOf<CreateKind?>(null) }
    var fabMenuExpanded by rememberSaveable { mutableStateOf(false) }
    val canCreate = !searchActive && !state.isSelectionMode && vm.clipboard == null && state.accessIssue == null
    LaunchedEffect(canCreate) {
        if (!canCreate) fabMenuExpanded = false
    }
    val dismissMenu = Modifier
        .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f))
        .clickable(interactionSource = null, indication = null) { fabMenuExpanded = false }
    var fabMenuHeight by remember { mutableIntStateOf(0) }
    var fabMenuCollapsedHeight by remember { mutableIntStateOf(Int.MAX_VALUE) }
    val aPull = rememberPullToRefreshState()
    val bPull = rememberPullToRefreshState()
    val pullRefreshState = if (pair.active == BrowserPane.A) aPull else bPull
    val aList = rememberLazyListState()
    val aGrid = rememberLazyGridState()
    val aTablet = rememberLazyGridState()
    val bList = rememberLazyListState()
    val bGrid = rememberLazyGridState()
    val bTablet = rememberLazyGridState()
    val aMemory = remember { BrowserScrollMemory() }
    val bMemory = remember { BrowserScrollMemory() }
    // Preserve the two horizontal chip positions even if the native pager
    // disposes the off-screen page or switches between quick/history chips.
    val aQuickChipScroll = rememberScrollState()
    val bQuickChipScroll = rememberScrollState()
    val aHistoryChipScroll = rememberScrollState()
    val bHistoryChipScroll = rememberScrollState()
    val chipScrollBoundary = remember {
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
                Offset(available.x, 0f)

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity =
                Velocity(available.x, 0f)
        }
    }
    val activeA = pair.active == BrowserPane.A
    val quickChipsA = rememberQuickChipsForPane(if (activeA) state else pair.inactive)
    val quickChipsB = rememberQuickChipsForPane(if (activeA) pair.inactive else state)
    val listState = if (activeA) aList else bList
    val gridState = if (activeA) aGrid else bGrid
    val tabletGridState = if (activeA) aTablet else bTablet
    val paneMemory = if (activeA) aMemory else bMemory
    val adaptive = rememberAdaptiveLayoutInfo()
    val showScrollTop by remember(listState, gridState, tabletGridState, state.viewMode, adaptive.isExpanded) {
        derivedStateOf {
            when {
                state.viewMode == ViewMode.LIST && adaptive.isExpanded -> tabletGridState.firstVisibleItemIndex > 3
                state.viewMode == ViewMode.LIST -> listState.firstVisibleItemIndex > 3
                else -> gridState.firstVisibleItemIndex > 5
            }
        }
    }

    val selectedItems = remember(state.items, state.selected) {
        state.items.filter { state.selected.contains(it.file.absolutePath) }
    }
    val selectedSize by vm.selectedSize.collectAsStateWithLifecycle()
    val selectedSizeRevision by vm.selectedSizeRevision.collectAsStateWithLifecycle()
    LaunchedEffect(selectedItems, state.opRevision, selectedSizeRevision, state.isLoading) {
        vm.updateSelectedSize(selectedItems)
    }
    val selectedSizeBytes = selectedSize.bytes
    val selectedArchives = remember(selectedItems) {
        selectedItems.filter { FormatRegistry.isArchiveFile(it.name) }
    }
    val allSelectedAreArchives = selectedItems.isNotEmpty() && selectedArchives.size == selectedItems.size

    val renderedPane = pair.active
    val renderedDirectory = state.currentDir
    fun activeRowsStillCurrent(): Boolean =
        (!spacesEnabled || (pagerInitialized && !pagerState.isScrollInProgress &&
            pagerState.settledPage == renderedPane.ordinal)) &&
            vm.isActiveBrowserPane(renderedPane, renderedDirectory, pair.activeEpoch)
    fun openItem(item: FileItem) {
        when {
            state.isSelectionMode -> vm.toggleSelect(item.file.absolutePath)
            item.isDirectory -> vm.navigateTo(item.file)
            FormatRegistry.isArchiveFile(item.name) -> {
                vm.recordInteraction(item.file)
                showExtract(item.file)
            }
            else -> vm.openFile(context, item.file)
        }
    }

    val handleItemClick: (FileItem) -> Unit = { item ->
        haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
        if (activeRowsStillCurrent()) {
            if (state.isSelectionMode) vm.toggleSelect(item.file.absolutePath) else openItem(item)
        }
    }

    val handleItemLongClick: (FileItem) -> Unit = { item ->
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        if (activeRowsStillCurrent()) vm.toggleSelect(item.file.absolutePath)
    }

    val itemContextActions = remember(confirmDelete, state.isSelectionMode, pair.active, pair.activeEpoch, state.currentDir) {
        FileContextActions(
            onOpenOrExtract = onOpenOrExtract@{ item ->
                if (!activeRowsStillCurrent()) return@onOpenOrExtract
                when {
                    item.isDirectory -> vm.navigateTo(item.file)
                    FormatRegistry.isArchiveFile(item.name) -> {
                        vm.recordInteraction(item.file)
                        showExtract(item.file)
                    }
                    else -> vm.openFile(context, item.file)
                }
            },
            onCopy = onCopy@{ item ->
                if (!activeRowsStillCurrent()) return@onCopy
                vm.setSelection(setOf(item.file.absolutePath))
                vm.copySelection()
            },
            onCut = onCut@{ item ->
                if (!activeRowsStillCurrent()) return@onCut
                vm.setSelection(setOf(item.file.absolutePath))
                vm.cutSelection()
            },
            onRename = { item -> if (activeRowsStillCurrent()) renameFile = item.file },
            onCompress = onCompress@{ item ->
                if (!activeRowsStillCurrent()) return@onCompress
                vm.setSelection(setOf(item.file.absolutePath))
                showCompressDialog = true
            },
            onProperties = { item -> if (activeRowsStillCurrent()) propsFile = item.file },
            onDelete = onDelete@{ item ->
                if (!activeRowsStillCurrent()) return@onDelete
                if (confirmDelete) {
                    vm.setSelection(setOf(item.file.absolutePath))
                    showDeleteConfirm = true
                } else {
                    vm.deleteFile(item.file) { r ->
                        showDeleteResultSnackbar(context, scope, snackbar, vm, vm.state.value.trashEnabled, r)
                    }
                }
            }
        )
    }

    val handleDropUris: (List<Uri>, File, () -> Unit) -> Unit = { uris, targetDir, onComplete ->
        launchDropUris(context, scope, snackbar, vm, state.elevationMode, uris, targetDir, onComplete)
    }

    var showUndoRedoPill by remember { mutableStateOf(false) }
    LaunchedEffect(state.opRevision, state.canUndo, state.canRedo) {
        if (!state.canUndo && !state.canRedo) {
            showUndoRedoPill = false
        } else if (vm.consumeUndoRedoPillRevision(state.opRevision)) {
            showUndoRedoPill = true
            delay(5_500L)
            showUndoRedoPill = false
        }
    }

    fun closeSearch() {
        if (!activeRowsStillCurrent()) return
        if (state.query.isNotBlank()) vm.recordSearchHistory(state.query)
        focusSearchOnOpen = false
        searchActive = false
        if (state.query.isNotEmpty()) vm.setQuery("")
    }

    val canSwitchPane = !state.isSelectionMode && !fabMenuExpanded && !showOverflow &&
        !vm.pastePreparing && grantTarget == null && grantRequest == null && pendingExtract == null &&
        preview.file == null && !showCompressDialog && !showDeleteConfirm && !showBatchRename &&
        renameFile == null && propsFile == null && createKind == null && conflict == null &&
        pendingBatchExtract.isEmpty() && !showSortSheet && !showVolumePicker && !dialogVisible &&
        !verifyActive && openWithFile == null && sfxProbeRequest == null && externalFile == null
    val latestCanSwitchPane by rememberUpdatedState(canSwitchPane)
    fun activatePane(pane: BrowserPane): Boolean {
        if (!latestCanSwitchPane || vm.dualBrowser.value.activeEpoch != pair.activeEpoch ||
            !vm.activateBrowserPane(pane)
        ) return false
        // A search can be restored without reopening the IME. The query,
        // chips and search-open flag belong only to that physical space.
        focusSearchOnOpen = false
        focusManager.clearFocus(force = true)
        keyboard?.hide()
        if (vm.state.value.query.isNotBlank()) paneSearch(pane).value = true
        return true
    }
    val latestActivatePane by rememberUpdatedState<(BrowserPane) -> Boolean> { activatePane(it) }
    val latestSpaceEnabled by rememberUpdatedState(spacesEnabled)

    // The native pager owns drag/slop/fling and lays out one page at rest.
    // The ViewModel owns commits: never switch on transient currentPage,
    // cancelled drags or partially visible adjacent rows.
    LaunchedEffect(pagerState, spacesEnabled) {
        if (!spacesEnabled) return@LaunchedEffect
        val initial = vm.dualBrowser.value.active.ordinal
        if (pagerState.settledPage != initial) pagerState.scrollToPage(initial)
        pagerInitialized = true
        snapshotFlow { pagerState.settledPage }.collect { settled ->
            val live = vm.dualBrowser.value.active
            val target = BrowserPane.entries[settled]
            if (target != live) {
                if (!latestSpaceEnabled || !latestActivatePane(target)) {
                    pagerState.scrollToPage(live.ordinal)
                }
            }
        }
    }
    fun claimDisplayedPane(pane: BrowserPane, directory: File): Boolean =
        pane == renderedPane && directory == renderedDirectory && activeRowsStillCurrent()

    fun claimToolbarPane(): Boolean = claimDisplayedPane(toolbarPane, toolbarState.currentDir)

    fun navigateToolbar(destination: File) {
        if (claimToolbarPane()) {
            paneSearch(toolbarPane).value = false
            focusSearchOnOpen = false
            vm.navigateTo(destination)
        }
    }

    fun openToolbarSearch(): Boolean {
        if (!claimToolbarPane()) return false
        focusSearchOnOpen = true
        paneSearch(toolbarPane).value = true
        return true
    }

    fun closeToolbarSearch() {
        if (!claimToolbarPane()) return
        closeSearch()
    }

    val openVolumesAction: () -> Unit = openVolumes@{
        if (!claimToolbarPane()) return@openVolumes
        val singleVolume = resolveSingleVolumeTarget(volumes)
        if (singleVolume != null) vm.switchVolume(singleVolume)
        else showVolumePicker = true
    }

    fun refreshFolder(fromPull: Boolean = false) {
        if (activeRowsStillCurrent() && !refreshing && !state.isLoading) {
            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
            vm.refresh(pullToRefresh = true, refreshOther = false,
                reusePullMeasurement = fromPull && measurementStartedByDrag)
        }
    }

    BackHandler(enabled = (spacesEnabled && !pagerOwnsActivePage) || fabMenuExpanded || searchActive ||
        state.isSelectionMode || vm.canGoUp()) {
        if (!activeRowsStillCurrent()) return@BackHandler
        when {
            fabMenuExpanded -> fabMenuExpanded = false
            searchActive -> closeSearch()
            state.isSelectionMode -> vm.clearSelection()
            else -> {
                haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                vm.navigateUp()
            }
        }
    }

    RoundedTopScaffold(
        modifier = Modifier.onPreviewKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown || !activeRowsStillCurrent()) return@onPreviewKeyEvent false
            when {
                event.isCtrlPressed && event.key == Key.F -> openToolbarSearch()
                event.key == Key.Escape -> when {
                    fabMenuExpanded -> { fabMenuExpanded = false; true }
                    searchActive -> { closeSearch(); true }
                    state.isSelectionMode -> { vm.clearSelection(); true }
                    else -> false
                }
                event.isAltPressed && event.key == Key.DirectionLeft && vm.canGoUp() -> { vm.navigateUp(); true }
                !searchActive && event.isCtrlPressed && event.key == Key.A -> { vm.selectAll(); true }
                !searchActive && event.isCtrlPressed && event.key == Key.C && state.isSelectionMode -> { vm.copySelection(); true }
                !searchActive && event.isCtrlPressed && event.key == Key.X && state.isSelectionMode -> { vm.cutSelection(); true }
                !searchActive && event.isCtrlPressed && event.key == Key.V && vm.clipboard != null -> {
                    vm.paste { r ->
                        if (r.isFailure) {
                            scope.launch { snackbar.showSnackbar(resources.getString(R.string.browser_paste_failed)) }
                        }
                    }
                    true
                }
                !searchActive && event.isCtrlPressed && event.isShiftPressed && event.key == Key.Z && state.canRedo -> {
                    vm.redo { r ->
                        if (r.isFailure) {
                            scope.launch { snackbar.showSnackbar(resources.getString(vm.archiveOpMessage(r.exceptionOrNull(), R.string.browser_redone, R.string.browser_redo_failed))) }
                        }
                    }
                    true
                }
                !searchActive && event.isCtrlPressed && !event.isShiftPressed && event.key == Key.Z && state.canUndo -> {
                    vm.undo { r ->
                        if (r.isFailure) {
                            scope.launch { snackbar.showSnackbar(resources.getString(vm.archiveOpMessage(r.exceptionOrNull(), R.string.browser_undone, R.string.browser_undo_failed))) }
                        }
                    }
                    true
                }
                !(searchActive || state.isSelectionMode || fabMenuExpanded || showSortSheet ||
                    showVolumePicker || showCompressDialog || showDeleteConfirm || showBatchRename ||
                    propsFile != null || renameFile != null || openWithFile != null ||
                    pendingExtract != null || pendingBatchExtract.isNotEmpty() || createKind != null || externalFile != null ||
                    preview.file != null || verifyActive || conflict != null || dialogVisible) &&
                    isBrowserRefreshShortcut(
                        event.nativeKeyEvent.keyCode,
                        ctrl = event.isCtrlPressed,
                        otherModifiers = event.isAltPressed || event.isMetaPressed || event.isShiftPressed
                    ) -> {
                    if (event.nativeKeyEvent.repeatCount == 0) refreshFolder()
                    true
                }
                else -> false
            }
        },
        barLifted = barLifted,
        snackbarHost = { DismissibleSnackbarHost(snackbar, if (canCreate) Modifier else Modifier.navigationBarsPadding()) },
        contentOverlay = {
            if (fabMenuExpanded && canCreate) Box(Modifier.fillMaxSize().then(dismissMenu))
        },
        floatingActionButton = {
            AnimatedVisibility(
                visible = canCreate,
                enter = fadeIn(KArchiverMotion.fastFade) +
                    scaleIn(initialScale = 0.8f, animationSpec = KArchiverMotion.snappyFloat) +
                    slideInVertically(KArchiverMotion.snappySpatial) { it / 3 },
                exit = fadeOut(KArchiverMotion.fastFade) +
                    scaleOut(targetScale = 0.78f, animationSpec = KArchiverMotion.snappyFloat) +
                    slideOutVertically(KArchiverMotion.snappySpatial) { it / 3 }
            ) {
                Column(
                    modifier = Modifier
                        .navigationBarsPadding()
                        .padding(top = 16.dp),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(0.dp)
                ) {
                    ScrollTopButton(
                        visible = showScrollTop && !fabMenuExpanded && fabMenuHeight <= fabMenuCollapsedHeight,
                        onClick = {
                            scope.launch {
                                when {
                                    state.viewMode == ViewMode.LIST && adaptive.isExpanded -> {
                                        if (tabletGridState.firstVisibleItemIndex > SCROLL_TOP_JUMP_THRESHOLD) {
                                            tabletGridState.scrollToItem(SCROLL_TOP_JUMP_THRESHOLD)
                                        }
                                        tabletGridState.animateScrollToItem(0)
                                    }
                                    state.viewMode == ViewMode.LIST -> {
                                        if (listState.firstVisibleItemIndex > SCROLL_TOP_JUMP_THRESHOLD) {
                                            listState.scrollToItem(SCROLL_TOP_JUMP_THRESHOLD)
                                        }
                                        listState.animateScrollToItem(0)
                                    }
                                    else -> {
                                        if (gridState.firstVisibleItemIndex > SCROLL_TOP_JUMP_THRESHOLD) {
                                            gridState.scrollToItem(SCROLL_TOP_JUMP_THRESHOLD)
                                        }
                                        gridState.animateScrollToItem(0)
                                    }
                                }
                            }
                        }
                    )
                    CreateFabMenu(
                        expanded = fabMenuExpanded,
                        translucent = translucentFab,
                        onExpandedChange = { if (activeRowsStillCurrent()) fabMenuExpanded = it },
                        onCreateFolder = { if (activeRowsStillCurrent()) createKind = CreateKind.FOLDER },
                        onCreateFile = { if (activeRowsStillCurrent()) createKind = CreateKind.FILE },
                        modifier = Modifier.onSizeChanged { size ->
                            fabMenuHeight = size.height
                            if (!fabMenuExpanded && size.height < fabMenuCollapsedHeight) {
                                fabMenuCollapsedHeight = size.height
                            }
                        }
                    )
                }
            }
        },
        topBar = {
            Box(
                Modifier
            ) {
                AnimatedContent(
                    targetState = state.isSelectionMode,
                    transitionSpec = {
                        val dir = if (targetState) -1 else 1
                        (fadeIn(KArchiverMotion.fastFade) +
                            slideInVertically(KArchiverMotion.snappySpatial) { dir * (it / 5) }) togetherWith
                            (fadeOut(KArchiverMotion.fastFade) +
                                slideOutVertically(KArchiverMotion.snappySpatial) { -dir * (it / 5) })
                    },
                    label = "topBarMode"
                ) { inSelection ->
                    if (inSelection) {
                        SelectionTopBar(
                            count = state.selected.size,
                            allSelected = state.items.isNotEmpty() && state.items.all { it.file.absolutePath in state.selected },
                            onClose = { if (activeRowsStillCurrent()) vm.clearSelection() },
                            onSelectAll = { if (activeRowsStillCurrent()) vm.selectAll() },
                            selectedSizeBytes = selectedSizeBytes,
                            selectedSizeCalculating = selectedSize.isCalculating,
                            selectedSizePartial = selectedSize.partial,
                            selectedSizeLimited = selectedSize.limited,
                            onInvertSelection = { if (activeRowsStillCurrent()) vm.invertSelection() }
                        )
                    } else {
                        composeKey(toolbarPane) {
                            SearchableTopBar(
                                searchActive = toolbarSearchActive,
                                query = toolbarState.query,
                                onQueryChange = { if (claimToolbarPane()) vm.setQuery(it) },
                                onCloseSearch = { closeToolbarSearch() },
                                label = "browserSearchBar",
                                onSearch = { q -> if (claimToolbarPane()) vm.recordSearchHistory(q) },
                                autoFocus = !spacesEnabled || focusSearchOnOpen
                            ) {
                                Column {
                                    BrowserTopBar(
                                        current = toolbarState.currentDir,
                                        volumes = volumes,
                                        itemCount = toolbarState.items.size,
                                        canGoUp = vm.canBrowseSystem() && vm.canGoUp(toolbarState.currentDir) && vm.isSystemPath(toolbarState.currentDir),
                                        onNavigateUp = { toolbarState.currentDir.parentFile?.let { navigateToolbar(it) } },
                                        showMenuButton = showMenuButton,
                                        onOpenDrawer = onOpenDrawer,
                                        onOpenVolumes = openVolumesAction,
                                        showUndoRedo = showUndoRedoPill,
                                        canUndo = state.canUndo,
                                        canRedo = state.canRedo,
                                        onUndo = {
                                            haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                            vm.undo { r ->
                                                scope.launch {
                                                    val res = snackbar.showSnackbar(
                                                        message = resources.getString(
                                                            vm.archiveOpMessage(r.exceptionOrNull(), R.string.browser_undone, R.string.browser_undo_failed)
                                                        ),
                                                        actionLabel = if (r.isSuccess) resources.getString(R.string.action_redo) else null,
                                                        duration = SnackbarDuration.Short
                                                    )
                                                    if (res == SnackbarResult.ActionPerformed) vm.redo()
                                                }
                                            }
                                        },
                                        onRedo = {
                                            haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                            vm.redo { r ->
                                                scope.launch {
                                                    snackbar.showSnackbar(
                                                        resources.getString(
                                                            vm.archiveOpMessage(r.exceptionOrNull(), R.string.browser_redone, R.string.browser_redo_failed)
                                                        )
                                                    )
                                                }
                                            }
                                        },
                                        onToggleSearch = { openToolbarSearch() },
                                        onRefresh = if (adaptive.isMediumOrExpanded) ({
                                            if (claimToolbarPane() && !refreshing && !vm.state.value.isLoading) {
                                                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                                                vm.refresh(pullToRefresh = true, refreshOther = false)
                                            }
                                        }) else null,
                                        refreshEnabled = !refreshing && !toolbarState.isLoading,
                                        // Sorting/view settings remain global, while their type filter follows the
                                        // explicitly active pane as before.
                                        onOpenSort = { if (activeRowsStillCurrent()) showSortSheet = true },
                                        showProgress = activeTaskCount > 0 && !dialogVisible,
                                        progressFraction = runningTask?.fraction ?: 0f,
                                        progressDeterminate = (runningTask?.total ?: 0L) > 0L,
                                        onShowProgress = vm::showProgressDialog,
                                        position = spacePosition
                                    )
                                    val currentPath = toolbarState.currentDir.absolutePath
                                    val isCurrentFavorite = currentPath in state.favorites
                                    Breadcrumbs(
                                        current = toolbarState.currentDir,
                                        volumes = volumes,
                                        systemBrowsing = vm.canBrowseSystem(),
                                        isFavorite = isCurrentFavorite,
                                        onToggleFavorite = favorite@{
                                            if (!claimToolbarPane()) return@favorite
                                            haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                            scope.launch {
                                                val added = vm.toggleFavorite(currentPath)
                                                snackbar.showSnackbar(
                                                    resources.getString(
                                                        if (added) R.string.browser_added_favorites else R.string.browser_removed_favorites
                                                    )
                                                )
                                            }
                                        },
                                        onNavigate = { navigateToolbar(it) },
                                        onOpenVolumes = openVolumesAction,
                                    )
                                }
                            }
                        }
                    }
                }
                if (fabMenuExpanded && canCreate) Box(Modifier.matchParentSize().then(dismissMenu))
            }
        }
    ) { padding ->
        fun chipModeFor(pane: BrowserPane, snapshot: BrowserUiState?): Int {
            if (snapshot == null || snapshot.accessIssue != null) return BROWSER_CHIP_MODE_HIDDEN
            val visible = if (pane == BrowserPane.A) quickChipsA else quickChipsB
            return when {
                !paneSearch(pane).value && visible -> 0
                paneSearch(pane).value && snapshot.query.isBlank() && searchHistory.isNotEmpty() -> 1
                else -> BROWSER_CHIP_MODE_HIDDEN
            }
        }
        val aChipMode = chipModeFor(BrowserPane.A, pair.snapshotFor(BrowserPane.A, state))
        val bChipMode = chipModeFor(BrowserPane.B, pair.snapshotFor(BrowserPane.B, state))
        val chipMode = if (activeA) aChipMode else bChipMode
        LaunchedEffect(chipMode, spacesEnabled) {
            if (chipMode == 1 && (!spacesEnabled || focusSearchOnOpen)) {
                when {
                    state.viewMode == ViewMode.LIST && adaptive.isExpanded ->
                        tabletGridState.scrollToItem(0)
                    state.viewMode == ViewMode.LIST ->
                        listState.scrollToItem(0)
                    else ->
                        gridState.scrollToItem(0)
                }
            }
        }
        val compact = LocalCompactBrowserRows.current
        val motion = LocalMicroAnimationsEnabled.current && KArchiverMotion.enabled
        // Both physical panes have independent transition lifetimes, including
        // while their strip is scrolled off or the other pane is active.
        val aChipTransition = rememberPaneChipTransition(aChipMode, motion)
        val bChipTransition = rememberPaneChipTransition(bChipMode, motion)
        val chipTransition = if (activeA) aChipTransition else bChipTransition
        val chipComposed = browserChipStripComposed(chipTransition.currentState, chipTransition.targetState)
        val browserChipsHeader: @Composable (BrowserPane, BrowserUiState, () -> Boolean) -> Unit = { pane, snapshot, canInteract ->
            val transition = if (pane == BrowserPane.A) aChipTransition else bChipTransition
            val targetMode = if (pane == BrowserPane.A) aChipMode else bChipMode
            fun claim(): Boolean = canInteract() && claimDisplayedPane(pane, snapshot.currentDir)
            transition.AnimatedContent(
                transitionSpec = {
                    (if (motion) fadeIn(tween(BROWSER_EMPTY_MOTION_MILLIS)) else EnterTransition.None) togetherWith
                        (if (motion) fadeOut(tween(BROWSER_EMPTY_MOTION_MILLIS)) else ExitTransition.None) using
                        SizeTransform(clip = true) { _, _ ->
                            if (motion) tween(BROWSER_EMPTY_MOTION_MILLIS) else snap()
                        }
                }
            ) { mode ->
                val interactive = mode == targetMode
                when (mode) {
                    0 -> {
                        val chipScroll = if (pane == BrowserPane.A) aQuickChipScroll else bQuickChipScroll
                        // Intentional single-line horizontal scroll keeps universal Browser quick
                        // filters compact while edge fades indicate additional chips off-screen.
                        CompactChipStrip {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalEdgeFade(chipScroll)
                                    .then(if (spacesEnabled) Modifier.nestedScroll(chipScrollBoundary) else Modifier)
                                    .horizontalScroll(chipScroll)
                                    .padding(vertical = if (compact) 0.dp else 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(chipSpacing(compact)),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val chipMod = Modifier.compactChipModifier(compact)
                                val chipStyle = compactChipTextStyle(compact)
                                FilterChip(
                                    modifier = chipMod,
                                    enabled = interactive,
                                    shapes = FilterChipDefaults.shapes(),
                                    selected = snapshot.quickFilter == BrowserQuickFilter.ARCHIVES,
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                        if (claim()) vm.setQuickFilter(if (snapshot.quickFilter == BrowserQuickFilter.ARCHIVES) null else BrowserQuickFilter.ARCHIVES)
                                    },
                                    label = { Text(stringResource(R.string.library_filter_archives), style = chipStyle, maxLines = 1) },
                                    leadingIcon = { Icon(AppSymbols.FolderZip, null, Modifier.size(chipIconSize(compact))) }
                                )
                                FilterChip(
                                    modifier = chipMod,
                                    enabled = interactive,
                                    shapes = FilterChipDefaults.shapes(),
                                    selected = snapshot.quickFilter == BrowserQuickFilter.MEDIA,
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                        if (claim()) vm.setQuickFilter(if (snapshot.quickFilter == BrowserQuickFilter.MEDIA) null else BrowserQuickFilter.MEDIA)
                                    },
                                    label = { Text(stringResource(R.string.library_recents_filter_media), style = chipStyle, maxLines = 1) },
                                    leadingIcon = { Icon(AppSymbols.Image, null, Modifier.size(chipIconSize(compact))) }
                                )
                                FilterChip(
                                    modifier = chipMod,
                                    enabled = interactive,
                                    shapes = FilterChipDefaults.shapes(),
                                    selected = snapshot.quickFilter == BrowserQuickFilter.DOCUMENTS,
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                        if (claim()) vm.setQuickFilter(if (snapshot.quickFilter == BrowserQuickFilter.DOCUMENTS) null else BrowserQuickFilter.DOCUMENTS)
                                    },
                                    label = { Text(stringResource(R.string.library_recents_filter_documents), style = chipStyle, maxLines = 1) },
                                    leadingIcon = { Icon(AppSymbols.Description, null, Modifier.size(chipIconSize(compact))) }
                                )
                                FilterChip(
                                    modifier = chipMod,
                                    enabled = interactive,
                                    shapes = FilterChipDefaults.shapes(),
                                    selected = snapshot.quickFilter == BrowserQuickFilter.APKS,
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                        if (claim()) vm.setQuickFilter(if (snapshot.quickFilter == BrowserQuickFilter.APKS) null else BrowserQuickFilter.APKS)
                                    },
                                    label = { Text(stringResource(R.string.library_recents_filter_apks), style = chipStyle, maxLines = 1) },
                                    leadingIcon = { Icon(AppSymbols.Android, null, Modifier.size(chipIconSize(compact))) }
                                )
                                FilterChip(
                                    modifier = chipMod,
                                    enabled = interactive,
                                    shapes = FilterChipDefaults.shapes(),
                                    selected = snapshot.quickFilter == BrowserQuickFilter.LARGE,
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                        if (claim()) vm.setQuickFilter(if (snapshot.quickFilter == BrowserQuickFilter.LARGE) null else BrowserQuickFilter.LARGE)
                                    },
                                    label = { Text(stringResource(R.string.library_filter_large), style = chipStyle, maxLines = 1) },
                                    leadingIcon = { Icon(AppSymbols.Storage, null, Modifier.size(chipIconSize(compact))) }
                                )
                            }
                        }
                    }
                    1 -> {
                        val chipScroll = if (pane == BrowserPane.A) aHistoryChipScroll else bHistoryChipScroll
                        // Intentional design: single-line scrollable chip row with edge fade.
                        CompactChipStrip {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalEdgeFade(chipScroll)
                                    .then(if (spacesEnabled) Modifier.nestedScroll(chipScrollBoundary) else Modifier)
                                    .horizontalScroll(chipScroll)
                                    .padding(vertical = if (compact) 0.dp else 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(chipSpacing(compact)),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                            val chipMod = Modifier.compactChipModifier(compact)
                            val chipStyle = compactChipTextStyle(compact)
                            searchHistory.forEach { recentQuery ->
                                SuggestionChip(
                                    modifier = chipMod,
                                    enabled = interactive,
                                    onClick = {
                                        if (claim()) {
                                            vm.setQuery(recentQuery)
                                            vm.recordSearchHistory(recentQuery)
                                        }
                                    },
                                    label = {
                                        Text(recentQuery, style = chipStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    },
                                    icon = { Icon(AppSymbols.History, null, Modifier.size(chipIconSize(compact))) }
                                )
                            }
                            AssistChip(
                                modifier = chipMod,
                                enabled = interactive,
                                onClick = { if (claim()) vm.clearSearchHistory() },
                                label = { Text(stringResource(R.string.browser_search_history_clear), style = chipStyle, maxLines = 1) },
                                leadingIcon = { Icon(AppSymbols.Close, null, Modifier.size(chipIconSize(compact))) }
                            )
                        }
                        }
                    }
                    else -> Box(Modifier.fillMaxWidth())
                }
            }
        }
        val activeContent: @Composable () -> Unit = {
        Column(Modifier.fillMaxSize()) {
            var showLoadingUi by remember { mutableStateOf(false) }
            LaunchedEffect(state.isLoading) {
                if (state.isLoading) {
                    delay(140L)
                    showLoadingUi = true
                } else {
                    showLoadingUi = false
                }
            }
            val searchHeader = rememberSiftHeaderPresentation(state)
            val hasSearchStatus = searchHeader.composed
            val connectSearchHeader = siftHeaderJoinsNextRow(hasSearchStatus,
                state.viewMode == ViewMode.LIST && !adaptive.isExpanded, vm.canGoUp(), state.items.isNotEmpty())
            val accessBannerIssue = state.accessIssue
            val hasAccessBanner = accessBannerIssue != null && state.items.isNotEmpty()
            var listHeaderHeightPx by remember { mutableIntStateOf(0) }
            val listHeaderContent: (@Composable () -> Unit)? = when {
                browserHasListHeader(chipComposed, hasSearchStatus, hasAccessBanner) -> {
                    {
                        Column(Modifier.fillMaxWidth().onSizeChanged { listHeaderHeightPx = it.height }) {
                            if (chipComposed) {
                                Box(Modifier.fillMaxWidth().testTag(BrowserChipsTag)) {
                                    browserChipsHeader(pair.active, state) { activeRowsStillCurrent() }
                                }
                            }
                            if (hasAccessBanner) {
                                AccessIssueBanner(
                                    issue = accessBannerIssue,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp)
                                )
                            }
                            if (hasSearchStatus) {
                                DeepSearchStatusCard(
                                    state = state,
                                    onPause = { if (activeRowsStillCurrent()) vm.pauseDeepSearch() },
                                    onContinue = { if (activeRowsStillCurrent()) vm.continueDeepSearch() },
                                    onStop = { if (activeRowsStillCurrent()) vm.stopDeepSearch() },
                                    onRestart = { if (activeRowsStillCurrent()) vm.refresh(refreshOther = false) },
                                    connectedToNextRow = connectSearchHeader,
                                    visibilityFraction = searchHeader.fraction
                                )
                            }
                        }
                    }
                }
                else -> null
            }
            KeepBrowserScrollAnchor(
                enabled = smartBrowserScroll,
                state = state,
                expanded = adaptive.isExpanded,
                hasHeader = listHeaderContent != null,
                hasParent = vm.canGoUp(),
                list = listState,
                grid = gridState,
                tablet = tabletGridState,
                memory = paneMemory,
            )
            val reveal = state.fileReveal
            val revealIndex = if (!state.isLoading && reveal?.pending == true) {
                reveal.lazyIndex(state.items, state.currentDir, listHeaderContent != null, vm.canGoUp())
            } else -1
            // Wait for the destination listing and its actual lazy-list offsets. The
            // file stays unselected, so ordinary tap and long-press retain their meaning.
            LaunchedEffect(reveal?.revision, state.isLoading, state.viewMode, adaptive.isExpanded,
                revealIndex, searchActive) {
                if (reveal?.pending != true || state.isLoading || searchActive) return@LaunchedEffect
                if (revealIndex < 0) {
                    vm.completeFileReveal(reveal.revision, found = false)
                    snackbar.showSnackbar(resources.getString(R.string.library_file_location_unavailable))
                    return@LaunchedEffect
                }
                when {
                    state.viewMode == ViewMode.LIST && adaptive.isExpanded ->
                        tabletGridState.scrollToItem(revealIndex)
                    state.viewMode == ViewMode.LIST -> listState.scrollToItem(revealIndex)
                    else -> gridState.scrollToItem(revealIndex)
                }
                if (vm.state.value.fileReveal?.revision != reveal.revision) return@LaunchedEffect
                flashingFileRevision = reveal.revision
                try {
                    delay(1800L)
                } finally {
                    if (flashingFileRevision == reveal.revision) flashingFileRevision = null
                    vm.completeFileReveal(reveal.revision, found = true)
                }
            }
            val flashingFilePath = reveal?.takeIf { it.revision == flashingFileRevision }?.path
            val matchingSize = folderSize.path == state.currentDir.absolutePath
            val draggingForInfo = shouldShowPullMeasurement(
                pullFingerHeld, pullRefreshState.distanceFraction, refreshing, state.accessIssue != null
            )
            // The pointer observer (not distanceFraction's release animation) owns visibility.
            // Starting/finishing background measurement never mounts the card on its own.
            LaunchedEffect(draggingForInfo, state.currentDir, pair.active) {
                if (draggingForInfo && !measurementStartedByDrag) {
                    vm.ensureFolderSize(state.currentDir, forceRecompute = true)
                    measurementStartedByDrag = true
                }
            }
            val showPullInfo = draggingForInfo && measurementStartedByDrag
            val latestRefreshing = rememberUpdatedState(refreshing)
            val observePullPointer = Modifier.pointerInput(pullRefreshState, state.currentDir, pair.active) {
                try {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        // A second tap during the first gesture's return animation isn't a new pull.
                        pullFingerHeld = !latestRefreshing.value && pullRefreshState.distanceFraction <= 0.08f
                        measurementStartedByDrag = false
                        try {
                            do {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                            } while (event.changes.any { it.pressed })
                        } finally {
                            pullFingerHeld = false
                        }
                    }
                } finally {
                    pullFingerHeld = false
                }
            }
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                androidx.compose.animation.AnimatedVisibility(
                    visible = showPullInfo,
                    enter = fadeIn(KArchiverMotion.fastFade) +
                        expandVertically(
                            animationSpec = KArchiverMotion.snappySize,
                            expandFrom = Alignment.Top
                        ) +
                        scaleIn(initialScale = 0.96f, animationSpec = KArchiverMotion.snappyFloat),
                    exit = fadeOut(KArchiverMotion.fastFade) +
                        shrinkVertically(
                            animationSpec = KArchiverMotion.snappySize,
                            shrinkTowards = Alignment.Top
                        )
                ) {
                    FolderPullInfoCard(
                        currentDir = state.currentDir,
                        items = state.items,
                        folderSizeBytes = if (matchingSize) folderSize.bytes else null,
                        isCalculatingSize = !matchingSize || folderSize.isCalculating,
                        skipped = if (matchingSize) folderSize.skipped else 0,
                        limited = matchingSize && folderSize.limited,
                        lastMeasuredBytes = if (matchingSize) folderSize.lastMeasuredBytes else null,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag(BrowserPullInfoTag)
                    )
                }
            }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                PullToRefreshBox(
                    isRefreshing = refreshing,
                    onRefresh = { refreshFolder(fromPull = true) },
                    state = pullRefreshState,
                    modifier = Modifier.fillMaxSize().then(observePullPointer),
                    indicator = {
                        PullToRefreshDefaults.LoadingIndicator(
                            state = pullRefreshState,
                            isRefreshing = refreshing,
                            modifier = Modifier.align(Alignment.TopCenter).padding(top = 6.dp)
                        )
                    }
                ) {
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        val upAction: (() -> Unit)? = if (vm.canGoUp()) { { if (activeRowsStillCurrent()) vm.navigateUp() } } else null
                        val accessIssue = state.accessIssue
                        val centerEmpty = browserCenteredEmptyLayout(
                            hasItems = state.items.isNotEmpty(),
                            hasParent = upAction != null,
                            hasSift = hasSearchStatus,
                            hasAccessIssue = accessIssue != null
                        )
                        val headerHeight = if (listHeaderContent != null) {
                            with(LocalDensity.current) { listHeaderHeightPx.toDp() }
                        } else 0.dp
                        val centeredEmptyHeight = if (centerEmpty) (maxHeight - headerHeight).coerceAtLeast(0.dp) else null
                        when {
                            !hasSearchStatus && state.items.isEmpty() && state.isLoading && state.searchDeep -> Unit
                            !hasSearchStatus && !state.isLoading && state.items.isEmpty() && upAction == null && accessIssue != null ->
                                AccessBlockedState(issue = accessIssue)
                            state.viewMode == ViewMode.LIST -> FileList(
                                state = state,
                                listState = listState,
                                onItemClick = handleItemClick,
                                onItemLongClick = handleItemLongClick,
                                onNavigateUp = upAction,
                                equalShapes = equalShapes,
                                onSelectionChange = { if (activeRowsStillCurrent()) vm.setSelection(it) },
                                tabletGridState = tabletGridState,
                                headerContent = listHeaderContent,
                                connectedSearchHeader = connectSearchHeader && searchHeader.visible,
                                contextActions = itemContextActions,
                                onDropUris = handleDropUris,
                                flashingFilePath = flashingFilePath,
                                centeredEmptyHeight = centeredEmptyHeight
                            )
                            else -> FileGrid(
                                state = state,
                                gridState = gridState,
                                onItemClick = handleItemClick,
                                onItemLongClick = handleItemLongClick,
                                onNavigateUp = upAction,
                                equalShapes = equalShapes,
                                onSelectionChange = { if (activeRowsStillCurrent()) vm.setSelection(it) },
                                headerContent = listHeaderContent,
                                contextActions = itemContextActions,
                                onDropUris = handleDropUris,
                                flashingFilePath = flashingFilePath,
                                centeredEmptyHeight = centeredEmptyHeight
                            )
                        }
                        // Keep the same scrolling host and measure on every ordinary
                        // navigation frame. The existing delayed indicator overlays
                        // the list's top inset rather than pushing/recreating its header.
                        androidx.compose.animation.AnimatedVisibility(
                            visible = state.isLoading && showLoadingUi && !state.searchDeep && !refreshing,
                            modifier = Modifier.align(Alignment.TopCenter),
                            enter = if (motion) fadeIn(tween(BROWSER_EMPTY_MOTION_MILLIS)) else EnterTransition.None,
                            exit = if (motion) fadeOut(tween(BROWSER_EMPTY_MOTION_MILLIS)) else ExitTransition.None
                        ) {
                            LinearWavyProgressIndicator(
                                Modifier.fillMaxWidth().padding(horizontal = 24.dp)
                            )
                        }
                    }
                }
            }
        }
        }
        Box(Modifier.fillMaxSize().padding(padding)) {
        if (spacesEnabled) {
            val switchLabel = stringResource(R.string.swipe_spaces_switch)
            val flingBehavior = PagerDefaults.flingBehavior(
                state = pagerState,
                snapAnimationSpec = if (motion) tween(180) else snap()
            )
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize()
                    .then(
                        if (state.isSelectionMode) {
                            // Disabling pager scrolling alone leaves an unconsumed horizontal
                            // drag inside a full-width clickable file row. Its UP can become
                            // a tap and change the selection. Own only horizontal slop while
                            // selection locks the pager; the list still owns vertical scrolling
                            // and its long-press drag-selection consumes movement first.
                            Modifier.pointerInput(Unit) {
                                detectHorizontalDragGestures { change, _ -> change.consume() }
                            }
                        } else Modifier
                    )
                    .testTag(SwipeSpacesHostTag).semantics {
                    // No visual dock, handle, indicator or tab selector.
                    // TalkBack/switch access can use the same one-page handoff.
                    customActions = if (canSwitchPane && pagerOwnsActivePage) listOf(
                        CustomAccessibilityAction(switchLabel) {
                            scope.launch { pagerState.animateScrollToPage(pair.active.other().ordinal,
                                animationSpec = if (motion) tween(180) else snap()) }
                            true
                        }
                    ) else emptyList()
                },
                flingBehavior = flingBehavior,
                userScrollEnabled = pagerInitialized && canSwitchPane &&
                    pagerState.settledPage == pair.active.ordinal,
                beyondViewportPageCount = 0,
                key = { BrowserPane.entries[it] }
            ) { page ->
                val paneId = BrowserPane.entries[page]
                if (paneId == pair.active) {
                    activeContent()
                } else {
                    val pane = pair.inactive
                    run {
                        // This adjacent page is only a read-only presentation
                        // during a swipe. No hidden dialog, task, selection,
                        // navigation or file action is ever composed here.
                        val passiveList = if (paneId == BrowserPane.A) aList else bList
                        val passiveGrid = if (paneId == BrowserPane.A) aGrid else bGrid
                        val passiveTablet = if (paneId == BrowserPane.A) aTablet else bTablet
                        val passiveMemory = if (paneId == BrowserPane.A) aMemory else bMemory
                        val parent = vm.canGoUp(pane.currentDir)
                        val banner = pane.accessIssue?.takeIf { pane.items.isNotEmpty() }
                        val passiveTransition = if (paneId == BrowserPane.A) aChipTransition else bChipTransition
                        val passiveChips = browserChipStripComposed(passiveTransition.currentState, passiveTransition.targetState)
                        val passiveSearch = rememberSiftHeaderPresentation(pane)
                        val passiveHeader: (@Composable () -> Unit)? =
                            if (passiveChips || banner != null || passiveSearch.composed) {
                                {
                                    Column(Modifier.fillMaxWidth()) {
                                        if (passiveChips) {
                                            browserChipsHeader(paneId, pane) { false }
                                        }
                                        if (banner != null) AccessIssueBanner(banner)
                                        if (passiveSearch.composed) DeepSearchStatusCard(
                                            state = pane,
                                            onPause = {}, onContinue = {}, onStop = {}, onRestart = {},
                                            connectedToNextRow = pane.items.isNotEmpty() || parent,
                                            visibilityFraction = passiveSearch.fraction
                                        )
                                    }
                                }
                            } else null
                        KeepBrowserScrollAnchor(
                            enabled = smartBrowserScroll, state = pane, expanded = adaptive.isExpanded,
                            hasHeader = passiveHeader != null, hasParent = parent,
                            list = passiveList, grid = passiveGrid, tablet = passiveTablet, memory = passiveMemory
                        )
                        val up: (() -> Unit)? = if (parent) ({}) else null
                        BoxWithConstraints(Modifier.fillMaxSize().clearAndSetSemantics {}) {
                            val passiveAccessIssue = pane.accessIssue
                            // Same centered empty state as the interactive page.
                            // A normal empty page has no quick-chip header; other
                            // empty contexts remain naturally laid out.
                            val centerEmpty = passiveHeader == null && browserCenteredEmptyLayout(
                                hasItems = pane.items.isNotEmpty(), hasParent = parent,
                                hasSift = passiveSearch.composed, hasAccessIssue = passiveAccessIssue != null
                            )
                            val emptyHeight = if (centerEmpty) maxHeight else null
                            // The same row/grid dimensions and scroll state as
                            // the active page; all callbacks are inert until
                            // settledPage upgrades it to the single owner.
                            when {
                                pane.items.isEmpty() && !pane.isLoading && !parent && passiveAccessIssue != null ->
                                    AccessBlockedState(issue = passiveAccessIssue)
                                pane.viewMode == ViewMode.LIST -> FileList(
                                    state = pane, listState = passiveList, tabletGridState = passiveTablet,
                                    onItemClick = {}, onItemLongClick = {}, onNavigateUp = up,
                                    equalShapes = equalShapes, headerContent = passiveHeader,
                                    connectedSearchHeader = passiveSearch.visible && (pane.items.isNotEmpty() || parent),
                                    centeredEmptyHeight = emptyHeight
                                )
                                else -> FileGrid(
                                    state = pane, gridState = passiveGrid,
                                    onItemClick = {}, onItemLongClick = {}, onNavigateUp = up,
                                    equalShapes = equalShapes, headerContent = passiveHeader,
                                    centeredEmptyHeight = emptyHeight
                                )
                            }
                            if (pane.isLoading) LinearWavyProgressIndicator(
                                Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(horizontal = 24.dp)
                            )
                        }
                    }
                }
            }
        } else {
            activeContent()
        }
        SelectionBottomBar(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding(),
            visible = state.isSelectionMode,
            canExtract = allSelectedAreArchives,
            onCopy = {
                haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                vm.copySelection()
            },
            onCut = {
                haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                vm.cutSelection()
            },
            onDelete = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                if (confirmDelete) showDeleteConfirm = true
                else vm.deleteSelection { r ->
                    showDeleteResultSnackbar(context, scope, snackbar, vm, vm.state.value.trashEnabled, r)
                }
            },
            onCompress = { showCompressDialog = true },
            onExtract = {
                if (selectedArchives.size == 1) {
                    showExtract(selectedArchives.first().file)
                } else if (selectedArchives.size > 1) {
                    pendingBatchExtract = selectedArchives.map { it.file }
                }
            },
            onShare = null,
            onOpenOverflow = { showOverflow = true },
            overflowContent = {
                val files = selectedItems.map { it.file }
                val single = files.singleOrNull()
                val canShareSelection = files.isNotEmpty() && files.none { it.isDirectory }
                val selectedPaths = files.map { it.absolutePath }
                val favCount = selectedPaths.count { it in state.favorites }
                val favState = when {
                    selectedPaths.isEmpty() -> null
                    favCount == 0 -> FavoriteSelectionState.NONE
                    favCount == selectedPaths.size -> FavoriteSelectionState.ALL
                    else -> FavoriteSelectionState.MIXED
                }
                FileOverflowMenu(
                    expanded = showOverflow,
                    onDismiss = { showOverflow = false },
                    single = single != null,
                    favoriteState = favState,
                    onAddFavorites = {
                        vm.clearSelection()
                        scope.launch {
                            vm.addFavorites(selectedPaths)
                            snackbar.showSnackbar(resources.getString(R.string.browser_added_favorites))
                        }
                    },
                    onRemoveFavorites = {
                        vm.clearSelection()
                        scope.launch {
                            vm.removeFavorites(selectedPaths)
                            snackbar.showSnackbar(resources.getString(R.string.browser_removed_favorites))
                        }
                    },
                    onInvertFavorites = {
                        vm.clearSelection()
                        scope.launch {
                            vm.invertFavorites(selectedPaths)
                            snackbar.showSnackbar(resources.getString(R.string.browser_favorites_updated))
                        }
                    },
                    onRename = if (single != null) { { renameFile = single } } else null,
                    onBatchRename = if (files.size > 1) { { showBatchRename = true } } else null,
                    onProperties = { if (single != null) propsFile = single },
                    onShare = if (canShareSelection) {
                        {
                            scope.launch {
                                shareFiles(context, files, vm::stageFileForExternal).onFailure {
                                    snackbar.showSnackbar(resources.getString(R.string.browser_cannot_share))
                                }
                            }
                        }
                    } else null,
                    onOpenWith = {
                        if (single != null) {
                            scope.launch {
                                val resolved = if (single.isDirectory) {
                                    Result.success(single)
                                } else {
                                    prepareFileForExternal(context, single, vm::stageFileForExternal)
                                }
                                val target = resolved.getOrNull()
                                if (target == null) {
                                    snackbar.showSnackbar(resources.getString(R.string.browser_cannot_open_with))
                                } else {
                                    val mime = if (target.isDirectory) "*/*"
                                    else FormatRegistry.forExtension(target.extension).mime
                                    openWithApps = queryOpenWith(context, target, mime)
                                    openWithOriginalFile = single
                                    openWithFile = target
                                }
                            }
                        }
                    },
                    onInspectMoltSfx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                        single != null && selectedItems.singleOrNull()?.isDirectory == false &&
                        isMoltSfxName(single.name)
                    ) { { sfxProbeRequest = single } } else null,
                    onCopyPath = {
                        copyPaths(context, files, quoteCopyPath)
                        scope.launch {
                            snackbar.showSnackbar(
                                resources.getString(
                                    if (files.size == 1) R.string.browser_path_copied else R.string.browser_paths_copied
                                )
                            )
                        }
                    }
                )
            }
        )
        ClipboardFloatingBar(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding(),
            visible = !state.isSelectionMode && vm.clipboard != null,
            count = vm.clipboard?.first?.size ?: 0,
            onPaste = paste@{
                if (!activeRowsStillCurrent()) return@paste
                vm.paste { r ->
                    scope.launch {
                        val res = snackbar.showSnackbar(
                            message = resources.getString(if (r.isSuccess) R.string.browser_pasted else R.string.browser_paste_failed),
                            actionLabel = if (r.isSuccess) resources.getString(R.string.action_undo) else null,
                            duration = SnackbarDuration.Short
                        )
                        if (res == SnackbarResult.ActionPerformed) vm.undo()
                    }
                }
            },
            onCancel = vm::cancelClipboard
        )
        }
    }

    if (showSortSheet) {
        SortSheet(state = state, vm = vm, onDismiss = { showSortSheet = false })
    }

    if (showVolumePicker) {
        VolumePickerDialog(
            current = state.currentDir,
            volumes = volumes,
            onPick = { vm.switchVolume(it); showVolumePicker = false },
            onDismiss = { showVolumePicker = false }
        )
    }

    // Consume Back even during the handoff from the incoming action window
    // to the preview window. The explorer still handles its own folder Back.
    val displayedPreview = preview
    fun ownsPreview(): Boolean {
        val live = vm.preview.value
        return displayedPreview.file != null && live.file == displayedPreview.file &&
            live.sessionId == displayedPreview.sessionId
    }
    BackHandler(enabled = displayedPreview.file != null) {
        if (ownsPreview()) vm.closePreview()
    }
    displayedPreview.file?.let { file ->
        composeKey(file, displayedPreview.sessionId) {
            PreviewSheet(
                archive = file,
                preview = displayedPreview,
                viewMode = state.viewMode,
                elevationMode = state.elevationMode,
                barLifted = barLifted,
                fallbackExtractDir = state.currentDir,
                sortBy = state.sortBy,
                sortAscending = state.ascending,
                foldersFirst = state.foldersFirst,
                onDismiss = { if (ownsPreview()) vm.closePreview() },
                onExitToFolder = {
                    if (ownsPreview()) {
                        vm.closePreview()
                        if (pendingExtract == file) showExtract(null)
                        if (externalFile == file) onExternalHandled()
                        vm.navigateTo(it)
                    }
                },
                onUnlock = { password -> if (ownsPreview()) vm.openPreview(file, password) }
            )
        }
    }

    var extractVerifyInline by remember { mutableStateOf(false) }

    BrowserActionFlows(
        vm = vm,
        state = state,
        selectedItems = selectedItems,
        propsFile = propsFile,
        onPropsFileChange = { propsFile = it },
        renameFile = renameFile,
        onRenameFileChange = { renameFile = it },
        showBatchRename = showBatchRename,
        onDismissBatchRename = { showBatchRename = false },
        openWithFile = openWithFile,
        openWithOriginalFile = openWithOriginalFile,
        openWithApps = openWithApps,
        onOpenWithReady = { file, apps ->
            openWithApps = apps
            openWithOriginalFile = null
            openWithFile = file
        },
        onDismissOpenWith = {
            openWithFile = null
            openWithOriginalFile = null
        },
        conflict = conflict,
        showDeleteConfirm = showDeleteConfirm,
        onDismissDeleteConfirm = { showDeleteConfirm = false },
        saveIncomingArchives = saveIncomingArchives,
        externalFile = externalFile,
        archiveChildOpen = preview.file != null || pendingExtract != null,
        onExternalHandled = onExternalHandled,
        onPendingExtractChange = { showExtract(it) },
        verify = verify,
        activeOp = activeOp,
        dialogVisible = dialogVisible,
        verifyActive = verifyActive,
        suppressVerifyDialog = extractVerifyInline && pendingExtract != null,
        createKind = createKind,
        onDismissCreate = { createKind = null },
        snackbar = snackbar,
        scope = scope
    )

    BrowserCompressFlow(
        visible = showCompressDialog,
        vm = vm,
        currentDir = state.currentDir,
        selectedItems = selectedItems,
        defaultCompressFormat = defaultCompressFormat,
        snackbar = snackbar,
        scope = scope,
        onDismiss = { showCompressDialog = false }
    )

    BrowserExtractFlows(
        vm = vm,
        currentDir = state.currentDir,
        pendingExtract = pendingExtract,
        requestedRecovery = pendingMoltRecovery,
        requestedSavedRecovery = pendingMoltSavedRecovery,
        sfxSelection = pendingMoltSfx,
        previewVisible = preview.file != null,
        onPendingExtractChange = {
            showExtract(it)
            if (it == null) extractVerifyInline = false
        },
        verify = verify,
        onOpenRecordedRecovery = { job -> showExtract(File(job.archivePath), job) },
        onInlineVerifyChange = { extractVerifyInline = it },
        onExtractionSubmitted = { file -> if (externalFile == file) onExternalHandled() },
        snackbar = snackbar,
        scope = scope
    )

    BatchExtractDialog(
        vm = vm,
        currentDir = state.currentDir,
        archives = pendingBatchExtract,
        onDismiss = { pendingBatchExtract = emptyList() },
        onStarted = { vm.clearSelection() },
        snackbar = snackbar,
        scope = scope
    )
}

internal fun resolveSingleVolumeTarget(volumes: List<AppVolume>): AppVolume? =
    volumes.singleOrNull()

