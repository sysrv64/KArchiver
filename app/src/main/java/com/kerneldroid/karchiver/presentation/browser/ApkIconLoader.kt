package com.kerneldroid.karchiver.presentation.browser

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

internal object ApkIconLoader {
    private const val ICON_PX = 96
    private const val MAX_CACHE_ENTRIES = 64
    private const val MAX_ICON_ENTRY_BYTES = 2L * 1024L * 1024L
    private const val MAX_BASE_APK_BYTES = 128L * 1024L * 1024L

    private val cache = LruCache<String, Bitmap>(MAX_CACHE_ENTRIES)
    private val gate = Semaphore(permits = 2)

    private fun cacheKey(path: String, lastModified: Long, size: Long): String =
        "$path:$lastModified:$size"

    private fun cacheKey(file: File): String =
        cacheKey(file.absolutePath, file.lastModified(), file.length())

    fun peek(file: File): Bitmap? = cache.get(cacheKey(file))

    fun peek(path: String, lastModified: Long, size: Long): Bitmap? =
        cache.get(cacheKey(path, lastModified, size))

    suspend fun load(context: Context, file: File): Bitmap? {
        val key = withContext(Dispatchers.IO) { cacheKey(file) }
        cache.get(key)?.let { return it }
        return gate.withPermit {
            cache.get(key)?.let { return@withPermit it }
            withContext(Dispatchers.IO) {
                try {
                    decodeIcon(context.applicationContext, file)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
            }?.also { bmp ->
                cache.put(key, bmp)
            }
        }
    }

    private suspend fun decodeIcon(context: Context, file: File): Bitmap? {
        currentCoroutineContext().ensureActive()
        if (!file.isFile || !file.canRead()) return null
        val ext = file.extension.lowercase()
        return when (ext) {
            "apk" -> loadFromApkFile(context, file)
            "apks", "apkm", "xapk" -> loadFromBundleZip(context, file)
            else -> null
        }
    }

    private fun loadFromApkFile(context: Context, apkFile: File): Bitmap? {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
        } ?: return null
        val appInfo = info.applicationInfo ?: return null
        appInfo.sourceDir = apkFile.absolutePath
        appInfo.publicSourceDir = apkFile.absolutePath
        val drawable = runCatching { appInfo.loadIcon(pm) }.getOrNull() ?: return null
        return drawableToBoundedBitmap(drawable)
    }

    private suspend fun loadFromBundleZip(context: Context, bundleFile: File): Bitmap? {
        ZipFile(bundleFile).use { zip ->
            currentCoroutineContext().ensureActive()
            val directIcon = zip.getEntry("icon.png")
                ?: zip.getEntry("icon.webp")
                ?: zip.entries().asSequence().firstOrNull { entry ->
                    !entry.isDirectory &&
                        !entry.name.contains('/') &&
                        (entry.name.equals("icon.png", true) || entry.name.equals("icon.webp", true))
                }
            if (directIcon != null) {
                if (directIcon.size > MAX_ICON_ENTRY_BYTES) return null
                val bytes = readEntryCapped(zip, directIcon, MAX_ICON_ENTRY_BYTES) ?: return null
                if (bytes.isNotEmpty()) {
                    decodeBoundedBitmap(bytes)?.let { return it }
                }
            }

            currentCoroutineContext().ensureActive()
            val baseEntry = zip.getEntry("base.apk")
                ?: zip.entries().asSequence().firstOrNull { entry ->
                    !entry.isDirectory && entry.name.endsWith(".apk", ignoreCase = true)
                }
            if (baseEntry == null || baseEntry.size <= 0L || baseEntry.size > MAX_BASE_APK_BYTES) {
                return null
            }

            val tmpDir = File(context.cacheDir, "apk_icon_tmp").apply { mkdirs() }
            val tmpApk = File.createTempFile("icon_", ".apk", tmpDir)
            try {
                zip.getInputStream(baseEntry).use { input ->
                    tmpApk.outputStream().use { output ->
                        val buf = ByteArray(64 * 1024)
                        var copied = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n <= 0) break
                            copied += n
                            if (copied > MAX_BASE_APK_BYTES) return null
                            output.write(buf, 0, n)
                        }
                    }
                }
                currentCoroutineContext().ensureActive()
                return loadFromApkFile(context, tmpApk)
            } finally {
                tmpApk.delete()
            }
        }
    }

    private suspend fun readEntryCapped(zip: ZipFile, entry: ZipEntry, maxBytes: Long): ByteArray? {
        zip.getInputStream(entry).use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) return null
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    private fun decodeBoundedBitmap(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= ICON_PX && bounds.outHeight / (sample * 2) >= ICON_PX) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        if (raw.width <= ICON_PX && raw.height <= ICON_PX) return raw
        val scaled = Bitmap.createScaledBitmap(raw, ICON_PX, ICON_PX, true)
        if (scaled !== raw) raw.recycle()
        return scaled
    }

    private fun drawableToBoundedBitmap(drawable: Drawable): Bitmap {
        val bitmap = Bitmap.createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, ICON_PX, ICON_PX)
        drawable.draw(canvas)
        return bitmap
    }
}
