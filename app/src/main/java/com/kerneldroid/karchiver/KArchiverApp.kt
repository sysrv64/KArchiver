package com.kerneldroid.karchiver

import com.kerneldroid.karchiver.data.bestEffort
import android.app.Application
import android.os.Build
import android.os.Process
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.serviceLoaderEnabled
import coil3.video.VideoFrameDecoder
import com.kerneldroid.karchiver.data.KArchiverTextBackend
import com.kerneldroid.karchiver.data.LocaleStore
import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.ShareStaging
import com.kerneldroid.karchiver.data.ThemeMode
import com.kerneldroid.karchiver.data.UndoStaging
import com.kerneldroid.karchiver.data.deleteSingle
import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.elevation.NightzukuEngine
import com.kerneldroid.karchiver.data.elevation.RootEngine
import com.kerneldroid.karchiver.data.elevation.ShizukuEngine
import com.kerneldroid.karchiver.data.log.KLog
import com.kerneldroid.karchiver.data.isolation.IsolatedZipInspector
import com.kerneldroid.karchiver.data.log.LogReport
import com.kerneldroid.karchiver.text.api.KArchiverTextRuntime
import com.kerneldroid.karchiver.text.api.TextAppearanceState
import com.kerneldroid.karchiver.text.api.TextThemeMode
import java.io.File
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class KArchiverApp : Application(), SingletonImageLoader.Factory {

    private val appExceptionHandler = CoroutineExceptionHandler { _, t ->
        KLog.e("KArchiverApp", "Uncaught coroutine error", t)
    }

    internal val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + appExceptionHandler)

    override fun onCreate() {
        super.onCreate()
        // The descriptor-only worker has an isolated UID: never initialize settings,
        // elevation engines, application caches or task/log infrastructure there.
        if (Build.VERSION.SDK_INT >= 28 && Process.isIsolated()) return
        if (BuildConfig.ISOLATED_ZIP_INSPECTION && Build.VERSION.SDK_INT >= 29) {
            IsolatedZipInspector.attach(this)
        }
        TaskManager.attach(this)
        ShizukuEngine.attachContext(this)
        NightzukuEngine.attachContext(this)
        RootEngine.attachContext(this)
        KArchiverTextRuntime.backend = KArchiverTextBackend(this)
        KArchiverTextRuntime.localeContextWrapper = { LocaleStore.wrap(it) }
        KArchiverTextRuntime.appearanceFlow = SettingsRepository(this).settings
            .map { s ->
                TextAppearanceState(
                    themeMode = when (s.themeMode) {
                        ThemeMode.SYSTEM -> TextThemeMode.SYSTEM
                        ThemeMode.LIGHT -> TextThemeMode.LIGHT
                        ThemeMode.DARK -> TextThemeMode.DARK
                        ThemeMode.OLED -> TextThemeMode.OLED
                    },
                    dynamicColor = s.dynamicColor,
                    seedColor = s.seedColor,
                    microAnimations = s.microAnimations,
                    equalShapes = s.equalShapes,
                    barLifted = true
                )
            }
            .stateIn(appScope, SharingStarted.Eagerly, TextAppearanceState(barLifted = true))
        runCatching { android.system.Os.setenv("TMPDIR", cacheDir.absolutePath, true) }
            .onFailure { KLog.w("KArchiverApp", "Failed to set TMPDIR", it) }
        if (RustBridge.isLoaded()) {
            runCatching { RustBridge.setLogFile(LogReport.rustLogFile(this).absolutePath) }
                .onFailure { KLog.e("KArchiverApp", "Failed to configure Rust log file", it) }
        } else {
            KLog.e("KArchiverApp", "Native engine unavailable at startup; running in limited fallback mode", RustBridge.loadError)
        }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            KLog.e("Crash", "Uncaught exception in ${thread.name}", throwable)
            previous?.uncaughtException(thread, throwable)
        }
        appScope.launch {
            val elevationMode = runCatching {
                SettingsRepository(this@KArchiverApp).settings.first().elevationMode
            }.getOrDefault("off")
            when (elevationMode) {
                "shizuku" -> ShizukuEngine.init(this@KArchiverApp)
                "nightzuku" -> NightzukuEngine.init(this@KArchiverApp)
            }
            cleanupStaleCaches()
        }
    }

    private fun cleanupStaleCaches() {
        val now = System.currentTimeMillis()
        val incomingCutoff = now - INCOMING_STALE_MS
        val stagingCutoff = now - STAGING_STALE_MS
        bestEffort {
            UndoStaging.cleanupPreviousSessions(cacheDir)
        }
        bestEffort {
            // This cleanup can race the first thumbnail request during startup.
            // Leave live staging files alone and expire abandoned files instead.
            val stale = now - APK_ICON_STALE_MS
            File(cacheDir, "apk_icon_tmp").listFiles()?.forEach { child ->
                if (child.lastModified() in 1L until stale) deleteSingle(child)
            }
        }
        bestEffort {
            val incomingDir = File(cacheDir, "incoming")
            if (incomingDir.isDirectory) {
                incomingDir.listFiles()?.forEach { child ->
                    if (child.lastModified() in 1L until incomingCutoff) {
                        bestEffort { deleteSingle(child) }
                    }
                }
            }
        }
        ShareStaging.cleanup(cacheDir, stagingCutoff)
        bestEffort {
            cacheDir.listFiles()?.forEach { child ->
                val name = child.name
                if (name == "open") {
                    // Opening one fresh document must not retain all older handoffs.
                    child.listFiles()?.forEach { request ->
                        if (request.lastModified() in 1L until stagingCutoff) {
                            bestEffort { deleteSingle(request) }
                        }
                    }
                } else if (STALE_CACHE_PREFIXES.any { name.startsWith(it) } &&
                    child.lastModified() in 1L until stagingCutoff
                ) {
                    bestEffort { deleteSingle(child) }
                }
            }
        }
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            // Coil also discovers SVG decoders via ServiceLoader. Disable that
            // registration; only a checked Glimpse SVG request gets a decoder.
            .serviceLoaderEnabled(false)
            .components {
                add(VideoFrameDecoder.Factory())
            }
            .build()

    companion object {
        private const val APK_ICON_STALE_MS = 24L * 60L * 60L * 1000L
        private const val INCOMING_STALE_MS = 15L * 60L * 1000L
        private const val STAGING_STALE_MS = 60L * 60L * 1000L
        private val STALE_CACHE_PREFIXES = listOf(
            "root-copy-",
            "elevated-compress-",
            "saf-compress-",
            "saf-extract-",
            "elevated-out-",
            "elevated-",
            "saf-entries-",
            "saf-meta-",
            "saf-trash-",
            "explorer-",
        )
    }
}
