package com.kerneldroid.karchiver

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kerneldroid.karchiver.data.IncomingUriResolver
import com.kerneldroid.karchiver.data.LocaleStore
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.ThemeMode
import com.kerneldroid.karchiver.presentation.KArchiverRoot
import com.kerneldroid.karchiver.presentation.onboard.OnboardScreen
import com.kerneldroid.karchiver.presentation.onboard.hasStoragePermission
import com.kerneldroid.karchiver.ui.theme.KArchiverTheme
import java.io.File

class MainActivity : ComponentActivity() {

    private val incomingFile = mutableStateOf<File?>(null)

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
        incomingFile.value = resolveIncoming(intent)
        setContent {
            val settingsRepo = remember { SettingsRepository(applicationContext) }
            val prefs by settingsRepo.settings.collectAsStateWithLifecycle(initialValue = null)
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
        incomingFile.value = resolveIncoming(intent)
    }

    private fun resolveIncoming(intent: Intent?): File? {
        if (intent?.action != Intent.ACTION_VIEW) return null
        val uri = intent.data ?: return null
        return IncomingUriResolver.resolve(this, uri)
    }
}
