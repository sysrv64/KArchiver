package com.kerneldroid.karchiver.presentation

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.AppSettings
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.ThemeMode
import com.kerneldroid.karchiver.data.TypeFilter
import com.kerneldroid.karchiver.presentation.browser.BrowserViewModel
import com.kerneldroid.karchiver.presentation.browser.ViewMode
import com.kerneldroid.karchiver.presentation.components.DismissibleSnackbarHost
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun LabDashboard(session: LabSession, vm: BrowserViewModel, navigate: (String) -> Unit) {
    val context = LocalContext.current.applicationContext
    val repo = remember(context) { SettingsRepository(context) }
    val prefs by repo.settings.collectAsStateWithLifecycle(initialValue = AppSettings())
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val host = remember { SnackbarHostState() }
    fun execute(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            } finally {
                busy = false
            }
        }
    }
    fun open(dir: File, mode: ViewMode) {
        vm.setTypeFilter(TypeFilter.ALL)
        vm.setQuickFilter(null)
        vm.setViewMode(mode)
        vm.navigateTo(dir)
        navigate(RootRoute.BROWSER)
    }
    Dialog(
        onDismissRequest = { if (!busy) session.opened = false },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(Modifier.padding(12.dp).widthIn(max = 560.dp).fillMaxWidth().fillMaxHeight(0.92f),
            shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.lab_test), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(enabled = !busy, onClick = { session.opened = false }) {
                        Text(stringResource(android.R.string.ok))
                    }
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(R.string.library_drawer_files, R.string.lab_ui, R.string.lab_states, R.string.lab_backend)
                        .forEachIndexed { index, label ->
                            FilterChip(selected = session.page == index, enabled = !busy,
                                onClick = { session.page = index }, label = { Text(stringResource(label)) })
                        }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Box(Modifier.weight(1f)) {
                    key(session.page) {
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            when (session.page) {
                                0 -> {
                                    Text(stringResource(R.string.lab_workspace_info))
                                    LabButton(stringResource(R.string.lab_rows, session.count), !busy) {
                                        session.count = when (session.count) { 12 -> 100; 100 -> 500; else -> 12 }
                                    }
                                    LabToggle(stringResource(R.string.lab_apk), session.apk, !busy) { session.apk = it }
                                    LabToggle(stringResource(R.string.lab_library), session.library, !busy) { session.library = it }
                                    LabButton(stringResource(R.string.lab_generate), !busy) {
                                        execute {
                                            val dir = createWorkspace(context, session.count, session.apk, session.library)
                                            session.workspace = dir
                                            session.selectRecents(true)
                                            vm.refreshRecents()
                                            open(dir, ViewMode.LIST)
                                        }
                                    }
                                    session.workspace?.let { root ->
                                        HorizontalDivider()
                                        Text(root.name, style = MaterialTheme.typography.titleSmall)
                                        LabToggle(stringResource(R.string.lab_recents), session.fixturesOnly, !busy) {
                                            session.selectRecents(it)
                                            vm.refreshRecents()
                                        }
                                        for (mode in ViewMode.entries) {
                                            LabButton(mode.name, !busy) { open(root, mode) }
                                        }
                                        for (dir in listOf("Empty", "Long list", "Copy from", "Paste here")) {
                                            LabButton(dir, !busy) { open(File(root, dir), ViewMode.LIST) }
                                        }
                                        for (name in listOf(SAMPLE_ZIP, "Damaged.zip")) {
                                            LabButton(name, !busy) {
                                                open(root, ViewMode.LIST)
                                                vm.openPreview(File(root, name))
                                            }
                                        }
                                    }
                                    HorizontalDivider()
                                    LabButton(stringResource(R.string.lab_restore_tabs), !busy) {
                                        execute { repo.setDrawerTabs(buildDrawerOrder(prefs.drawerTabs)) }
                                    }
                                    for ((route, label) in listOf(
                                        RootRoute.HOME to R.string.library_drawer_home,
                                        RootRoute.RECENTS to R.string.library_drawer_recents,
                                        RootRoute.HISTORY to R.string.library_drawer_history,
                                        RootRoute.TRASH to R.string.library_drawer_trash,
                                        RootRoute.PROCESSES to R.string.library_drawer_processes,
                                        RootRoute.SETTINGS to R.string.library_drawer_settings
                                    )) LabButton(stringResource(label), !busy) { navigate(route) }
                                }
                                1 -> {
                                    LabButton(stringResource(R.string.lab_font, if (session.scale == 0f) "Auto" else "×${session.scale}")) {
                                        session.scale = when (session.scale) { 0f -> 1.3f; 1.3f -> 1.6f; 1.6f -> 2f; else -> 0f }
                                    }
                                    LabToggle("RTL", session.rtl) { session.rtl = it }
                                    LabButton(stringResource(R.string.lab_theme, prefs.themeMode.name), !busy) {
                                        execute { repo.setThemeMode(ThemeMode.entries[(prefs.themeMode.ordinal + 1) % ThemeMode.entries.size]) }
                                    }
                                    LabToggle(stringResource(R.string.lab_motion_toggle), prefs.microAnimations, !busy) {
                                        execute { repo.setMicroAnimations(it) }
                                    }
                                    LabToggle(stringResource(R.string.lab_shape), prefs.equalShapes, !busy) {
                                        execute { repo.setEqualShapes(it) }
                                    }
                                    LabToggle(stringResource(R.string.lab_folders), prefs.thematicIcons, !busy) {
                                        execute { repo.setThematicIcons(it) }
                                    }
                                    LabToggle("Glimpse", prefs.apkSvgPreviews, !busy) { execute { repo.setApkSvgPreviews(it) } }
                                    LabToggle("Sift", prefs.searchInArchives, !busy) { execute { repo.setSearchInArchives(it) } }
                                    LabButton(stringResource(R.string.lab_reset_ui)) {
                                        session.scale = 0f
                                        session.rtl = false
                                    }
                                    LabButton("Snackbar") {
                                        scope.launch { host.showSnackbar("Test Mode · $TOKEN", actionLabel = "OK") }
                                    }
                                }
                                2 -> LabStates(navigate)
                                3 -> {
                                    Text(stringResource(R.string.lab_backend_info))
                                    LabButton(stringResource(R.string.lab_run), !busy) {
                                        execute {
                                            session.report = ""
                                            session.report = runBackendChecks(context)
                                        }
                                    }
                                    Text(session.report, style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    }
                    DismissibleSnackbarHost(host, Modifier.align(Alignment.BottomCenter))
                }
            }
        }
    }
}

@Composable
internal fun LabButton(label: String, enabled: Boolean = true, action: () -> Unit) {
    OutlinedButton(onClick = action, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text(label) }
}

@Composable
private fun LabToggle(label: String, value: Boolean, enabled: Boolean = true, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = value, onCheckedChange = change, enabled = enabled)
    }
}
