package com.kerneldroid.karchiver

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.kerneldroid.karchiver.data.IncomingUriResolver
import com.kerneldroid.karchiver.data.LocaleStore
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.ThemeMode
import com.kerneldroid.karchiver.presentation.KArchiverRoot
import com.kerneldroid.karchiver.presentation.onboard.OnboardScreen
import com.kerneldroid.karchiver.presentation.onboard.hasStoragePermission
import com.kerneldroid.karchiver.ui.theme.KArchiverTheme
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class MainThemePrefs(
    val themeMode: ThemeMode,
    val dynamicColor: Boolean,
    val seedColor: Long?,
    val microAnimations: Boolean
)

class MainActivity : ComponentActivity() {

    private val incomingFile = mutableStateOf<File?>(null)
    private var incomingJob: Job? = null

    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleStore.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        LocaleStore.migrateToSystem(this)
        WindowCompat.enableEdgeToEdge(window)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            resolveIncomingAsync(intent)
        }
        setContent {
            val settingsRepo = remember { SettingsRepository(applicationContext) }
            val themePrefsFlow = remember(settingsRepo) {
                settingsRepo.settings
                    .map { s ->
                        MainThemePrefs(
                            themeMode = s.themeMode,
                            dynamicColor = s.dynamicColor,
                            seedColor = s.seedColor,
                            microAnimations = s.microAnimations
                        )
                    }
                    .distinctUntilChanged()
            }
            val prefs by themePrefsFlow.collectAsStateWithLifecycle(initialValue = null)
            KArchiverTheme(
                themeMode = prefs?.themeMode ?: ThemeMode.SYSTEM,
                dynamicColor = prefs?.dynamicColor ?: true,
                seedColor = prefs?.seedColor?.let { Color(it.toULong()) },
                microAnimations = prefs?.microAnimations ?: true
            ) {
                var hasPerm by remember { mutableStateOf(hasStoragePermission(this)) }
                LifecycleResumeEffect(Unit) {
                    val now = hasStoragePermission(this@MainActivity)
                    if (now != hasPerm) hasPerm = now
                    onPauseOrDispose { }
                }
                LaunchedEffect(hasPerm) {
                    if (hasPerm) {
                        maybeRequestNotificationPermission()
                    }
                }
                if (hasPerm) {
                    KArchiverRoot(
                        incomingFile = incomingFile.value,
                        onIncomingHandled = { incomingFile.value = null }
                    )
                } else {
                    OnboardScreen(onGranted = { hasPerm = hasStoragePermission(this) })
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        resolveIncomingAsync(intent)
    }

    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (prefs.getBoolean(KEY_NOTIF_PERM_REQUESTED, false)) return
        prefs.edit().putBoolean(KEY_NOTIF_PERM_REQUESTED, true).apply()
        requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun resolveIncomingAsync(intent: Intent?) {
        if (intent == null || intent.action != Intent.ACTION_VIEW) return
        if (intent.getBooleanExtra(EXTRA_INCOMING_HANDLED, false)) return
        val uri = intent.data ?: return
        intent.putExtra(EXTRA_INCOMING_HANDLED, true)
        intent.action = null
        intent.data = null
        incomingJob?.cancel()
        incomingJob = lifecycleScope.launch {
            val resolved = withContext(Dispatchers.IO) {
                IncomingUriResolver.resolve(applicationContext, uri)
            }
            if (resolved != null) {
                incomingFile.value = resolved
            }
        }
    }

    private companion object {
        const val EXTRA_INCOMING_HANDLED = "com.kerneldroid.karchiver.INCOMING_HANDLED"
        const val PREFS_NAME = "karchiver_prefs"
        const val KEY_NOTIF_PERM_REQUESTED = "notif_perm_requested"
    }
}
