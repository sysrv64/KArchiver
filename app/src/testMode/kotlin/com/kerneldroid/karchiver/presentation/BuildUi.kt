package com.kerneldroid.karchiver.presentation

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import android.content.Context
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.DEFAULT_DRAWER_TABS
import com.kerneldroid.karchiver.data.DRAWER_TAB_PROCESSES
import com.kerneldroid.karchiver.data.DRAWER_TAB_TRASH
import com.kerneldroid.karchiver.data.insertDrawerTab
import com.kerneldroid.karchiver.data.SettingsRepository
import kotlinx.coroutines.flow.first
import java.io.File

internal fun buildDrawerOrder(order: List<String>) =
    (DEFAULT_DRAWER_TABS + DRAWER_TAB_TRASH + DRAWER_TAB_PROCESSES).fold(order) { tabs, key ->
        if (key in tabs) tabs else insertDrawerTab(tabs, key)
    }

@Volatile private var scanRoot: File? = null
internal fun buildRecentRoots(roots: List<File>) = scanRoot?.let { listOf(it) } ?: roots

internal class LabSession : ViewModel() {
    var opened by mutableStateOf(false)
    var scale by mutableStateOf(0f)
    var rtl by mutableStateOf(false)
    var workspace by mutableStateOf<File?>(null)
    var fixturesOnly by mutableStateOf(false)
        private set
    var page by mutableStateOf(0)
    var report by mutableStateOf("")
    var count by mutableStateOf(12)
    var apk by mutableStateOf(false)
    var library by mutableStateOf(false)

    fun selectRecents(enabled: Boolean) {
        scanRoot = if (enabled) workspace else null
        fixturesOnly = scanRoot != null
    }

    override fun onCleared() { if (scanRoot == workspace) scanRoot = null }
}

@Composable
fun KArchiverRoot(incomingFile: File? = null, onIncomingHandled: () -> Unit = {}) {
    val session: LabSession = viewModel()
    val context = LocalContext.current.applicationContext
    LaunchedEffect(context) {
        val flags = context.getSharedPreferences("lab", Context.MODE_PRIVATE)
        if (!flags.getBoolean("drawerInitialized", false)) {
            val repo = SettingsRepository(context)
            repo.setDrawerTabs(buildDrawerOrder(repo.settings.first().drawerTabs))
            flags.edit().putBoolean("drawerInitialized", true).apply()
        }
    }
    val density = LocalDensity.current
    CompositionLocalProvider(
        LocalDensity provides if (session.scale == 0f) density else Density(density.density, session.scale),
        LocalLayoutDirection provides if (session.rtl) LayoutDirection.Rtl else LocalLayoutDirection.current
    ) {
        AppShell(incomingFile, onIncomingHandled) { vm, navigate ->
            FilledTonalButton(
                onClick = { session.opened = true },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
            ) { Text(stringResource(R.string.lab_test)) }
            if (session.opened) {
                LabDashboard(session, vm) { route ->
                    session.opened = false
                    navigate(route)
                }
            }
        }
    }
}
