package com.kerneldroid.karchiver.presentation.browser

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Bounded, configuration-aware loader for installed app icons displayed on direct child folders
 * under Android/data, Android/obb, and Android/media. Never instantiates target app code.
 */
internal object InstalledAppIconLoader {
    private const val ICON_PX = ApkPreviewSafety.ICON_PX
    private const val MAX_DRAWABLE_DIM = 8192

    private data class Stamp(
        val packageName: String,
        val versionCode: Long,
        val lastUpdateTime: Long,
        val iconRes: Int
    )

    private data class Key(val stamp: Stamp, val config: Configuration)

    private val cache = ApkPreviewCache<Key, Bitmap>(96, 15_000L, SystemClock::elapsedRealtime)
    private val missingCache = ApkPreviewCache<Pair<String, Configuration>, Unit>(128, 15_000L, SystemClock::elapsedRealtime)
    private val gate = Semaphore(permits = 2)
    private val packageLocks = Array(16) { Mutex() }

    suspend fun load(context: Context, packageName: String): Bitmap? = withContext(Dispatchers.IO) {
        if (!InstalledAppIconSafety.isValidPackageName(packageName)) return@withContext null
        val ctx = currentCoroutineContext()
        ctx.ensureActive()
        val config = Configuration(context.resources.configuration)
        val missingKey = packageName to config
        if (missingCache.get(missingKey) != null) return@withContext null

        val pm = context.packageManager
        val info = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, 0)
            }
        } catch (_: PackageManager.NameNotFoundException) {
            missingCache.put(missingKey, null)
            return@withContext null
        } catch (_: SecurityException) {
            missingCache.put(missingKey, null)
            return@withContext null
        } catch (_: RuntimeException) {
            missingCache.put(missingKey, null)
            return@withContext null
        }

        val appInfo = info.applicationInfo
        if (appInfo == null || appInfo.icon == 0) {
            missingCache.put(missingKey, null)
            return@withContext null
        }
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        val stamp = Stamp(packageName, versionCode, info.lastUpdateTime, appInfo.icon)
        val key = Key(stamp, config)
        cache.get(key)?.let { return@withContext it.bitmap }

        packageLocks[(packageName.hashCode() and Int.MAX_VALUE) % packageLocks.size].withLock {
            gate.withPermit {
                ctx.ensureActive()
                cache.get(key)?.let { return@withPermit it.bitmap }
                val bitmap = try {
                    val drawable = pm.getApplicationIcon(appInfo)
                    ctx.ensureActive()
                    drawableToBoundedBitmap(drawable)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                } catch (_: OutOfMemoryError) {
                    // Never cache transient memory pressure failures.
                    return@withPermit null
                }
                try {
                    ctx.ensureActive()
                } catch (e: CancellationException) {
                    bitmap?.recycle()
                    throw e
                }
                if (config != context.resources.configuration) {
                    bitmap?.recycle()
                    return@withPermit null
                }
                cache.put(key, bitmap)
                bitmap
            }
        }
    }

    private fun drawableToBoundedBitmap(drawable: Drawable): Bitmap? {
        if (drawable.intrinsicWidth > MAX_DRAWABLE_DIM || drawable.intrinsicHeight > MAX_DRAWABLE_DIM) {
            return null
        }
        val bitmap = createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, ICON_PX, ICON_PX)
        drawable.draw(canvas)
        return bitmap
    }
}
