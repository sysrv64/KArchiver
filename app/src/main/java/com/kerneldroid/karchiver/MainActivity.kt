package com.kerneldroid.karchiver

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.kerneldroid.karchiver.data.FormatRegistry
import com.kerneldroid.karchiver.data.IncomingUriResolver
import com.kerneldroid.karchiver.data.LocaleStore
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.ThemeMode
import com.kerneldroid.karchiver.presentation.KArchiverRoot
import com.kerneldroid.karchiver.presentation.onboard.OnboardScreen
import com.kerneldroid.karchiver.presentation.onboard.hasStoragePermission
import com.kerneldroid.karchiver.text.api.KArchiverTextRuntime
import com.kerneldroid.karchiver.text.api.OwnProviderLaunchRegistry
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
    private var resolvingIncomingUri: Uri? = null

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
            if (!handleOwnProviderTextIntent(intent)) {
                resolveIncomingAsync(intent)
            }
        } else {
            // The root saves an already-presented incoming surface. A transfer
            // not handed to it yet belongs to the Activity until resolved.
            incomingFile.value = savedInstanceState.getString(STATE_PENDING_INCOMING_FILE)?.let(::File)
            savedInstanceState.getString(STATE_RESOLVING_INCOMING_URI)?.let { resolveIncomingUri(it.toUri()) }
        }
        val cachedTheme = readCachedThemePrefs()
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
            val prefs by themePrefsFlow.collectAsStateWithLifecycle(initialValue = cachedTheme)
            LaunchedEffect(prefs) {
                saveCachedThemePrefs(prefs)
            }
            KArchiverTheme(
                themeMode = prefs.themeMode,
                dynamicColor = prefs.dynamicColor,
                seedColor = prefs.seedColor?.let { Color(it.toULong()) },
                microAnimations = prefs.microAnimations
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

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_PENDING_INCOMING_FILE, incomingFile.value?.absolutePath)
        outState.putString(STATE_RESOLVING_INCOMING_URI, resolvingIncomingUri?.toString())
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!handleOwnProviderTextIntent(intent)) {
            setIntent(intent)
            resolveIncomingAsync(intent)
        }
    }

    private fun handleOwnProviderTextIntent(intent: Intent?): Boolean {
        if (intent == null || intent.action != Intent.ACTION_VIEW) return false
        if (intent.getBooleanExtra(EXTRA_INCOMING_HANDLED, false)) return false
        val uri = intent.data ?: return false
        if (!uri.scheme.equals("content", ignoreCase = true) ||
            !uri.authority.equals("$packageName.provider", ignoreCase = true)
        ) {
            return false
        }
        intent.putExtra(EXTRA_INCOMING_HANDLED, true)
        intent.action = null
        intent.data = null
        val registered = OwnProviderLaunchRegistry.take(uri.toString())
        if (registered != null &&
            (FormatRegistry.isTextFile(registered.displayName) ||
                registered.displayName.endsWith(".svg", ignoreCase = true) ||
                FormatRegistry.isUnrecognizedFile(registered.displayName))
        ) {
            val launchIntent = KArchiverTextRuntime.createLaunchIntent(this, registered)
            lifecycleScope.launch {
                startActivity(launchIntent)
            }
        }
        return true
    }

    private fun readCachedThemePrefs(): MainThemePrefs {
        val sp = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val mode = runCatching {
            ThemeMode.valueOf(sp.getString(KEY_THEME_MODE, ThemeMode.SYSTEM.name) ?: ThemeMode.SYSTEM.name)
        }.getOrDefault(ThemeMode.SYSTEM)
        val dynamicColor = sp.getBoolean(KEY_DYNAMIC_COLOR, true)
        val seedColor = if (sp.contains(KEY_SEED_COLOR)) sp.getLong(KEY_SEED_COLOR, 0L) else null
        val microAnimations = sp.getBoolean(KEY_MICRO_ANIMATIONS, true)
        return MainThemePrefs(
            themeMode = mode,
            dynamicColor = dynamicColor,
            seedColor = seedColor,
            microAnimations = microAnimations
        )
    }

    private fun saveCachedThemePrefs(prefs: MainThemePrefs) {
        val sp = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        sp.edit().apply {
            putString(KEY_THEME_MODE, prefs.themeMode.name)
            putBoolean(KEY_DYNAMIC_COLOR, prefs.dynamicColor)
            if (prefs.seedColor != null) putLong(KEY_SEED_COLOR, prefs.seedColor) else remove(KEY_SEED_COLOR)
            putBoolean(KEY_MICRO_ANIMATIONS, prefs.microAnimations)
            apply()
        }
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
        prefs.edit { putBoolean(KEY_NOTIF_PERM_REQUESTED, true) }
        requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun resolveIncomingAsync(intent: Intent?) {
        if (intent == null || intent.action != Intent.ACTION_VIEW) return
        if (intent.getBooleanExtra(EXTRA_INCOMING_HANDLED, false)) return
        val uri = intent.data ?: return
        intent.putExtra(EXTRA_INCOMING_HANDLED, true)
        intent.action = null
        intent.data = null
        resolveIncomingUri(uri)
    }

    private fun resolveIncomingUri(uri: Uri) {
        incomingJob?.cancel()
        resolvingIncomingUri = uri
        incomingJob = lifecycleScope.launch {
            val resolved = withContext(Dispatchers.IO) {
                IncomingUriResolver.resolve(applicationContext, uri)
            }
            resolvingIncomingUri = null
            if (resolved != null) incomingFile.value = resolved
        }
    }

    private companion object {
        const val STATE_PENDING_INCOMING_FILE = "pending_incoming_file"
        const val STATE_RESOLVING_INCOMING_URI = "resolving_incoming_uri"
        const val EXTRA_INCOMING_HANDLED = "com.kerneldroid.karchiver.INCOMING_HANDLED"
        const val PREFS_NAME = "karchiver_prefs"
        const val KEY_NOTIF_PERM_REQUESTED = "notif_perm_requested"
        const val KEY_THEME_MODE = "cached_theme_mode"
        const val KEY_DYNAMIC_COLOR = "cached_dynamic_color"
        const val KEY_SEED_COLOR = "cached_seed_color"
        const val KEY_MICRO_ANIMATIONS = "cached_micro_animations"
    }
}
