package com.kerneldroid.karchiver.presentation.browser

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import androidx.core.content.res.ResourcesCompat
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.SystemClock
import android.util.TypedValue
import com.kerneldroid.karchiver.data.availableStorageBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

internal object ApkIconLoader {
    private const val ICON_PX = ApkPreviewSafety.ICON_PX
    private const val MAX_ICON_ENTRY_BYTES = ApkPreviewSafety.MAX_ICON_BYTES
    private const val MAX_BASE_APK_BYTES = ApkPreviewSafety.MAX_BASE_APK_BYTES
    private const val FREE_STAGE_RESERVE = 16L * 1024 * 1024

    private data class Key(val file: ApkPreviewStamp, val config: Configuration)

    private val cache = ApkPreviewCache<Key, Bitmap>(64, 10_000L, SystemClock::elapsedRealtime)
    private val gate = Semaphore(permits = 2)
    // Coalesce visible rows requesting the same file without an unbounded per-path map.
    private val fileLocks = Array(16) { Mutex() }
    private val stageLock = Mutex()

    suspend fun load(context: Context, file: File, cacheResult: Boolean = true): Bitmap? = withContext(Dispatchers.IO) {
        val ctx = currentCoroutineContext()
        val config = Configuration(context.resources.configuration)
        fun key(): Key? = ApkPreviewStamp.read(file)?.let { Key(it, config) }
        val initial = key() ?: return@withContext null
        if (cacheResult) cache.get(initial)?.let { return@withContext it.bitmap }
        fileLocks[(file.absolutePath.hashCode() and Int.MAX_VALUE) % fileLocks.size].withLock {
            gate.withPermit {
                // A file or access grant may have changed while waiting for a decoder.
                ctx.ensureActive()
                val current = key() ?: return@withPermit null
                if (cacheResult) cache.get(current)?.let { return@withPermit it.bitmap }
                val bitmap = try {
                    decodeIcon(context, file, current.file) { ctx.ensureActive() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                } catch (_: OutOfMemoryError) {
                    // Last-resort fallback for platform/native decode memory pressure, never cache it.
                    return@withPermit null
                }
                try {
                    ctx.ensureActive()
                } catch (e: CancellationException) {
                    bitmap?.recycle()
                    throw e
                }
                if (current != key() || config != context.resources.configuration) {
                    bitmap?.recycle()
                    return@withPermit null
                }
                if (cacheResult) cache.put(current, bitmap)
                bitmap
            }
        }
    }

    private suspend fun decodeIcon(context: Context, file: File, stamp: ApkPreviewStamp, checkActive: () -> Unit): Bitmap? {
        checkActive()
        if (!ApkPreviewSafety.acceptZip(file, checkActive) || ApkPreviewStamp.read(file) != stamp) return null
        return when (file.extension.lowercase()) {
            "apk" -> loadFromApkFile(context, file, checkActive, stamp)
            "apks", "apkm", "xapk" -> loadFromBundleZip(context, file, checkActive)
            else -> null
        }
    }

    private fun loadFromApkFile(context: Context, apkFile: File, checkActive: () -> Unit,
                                stamp: ApkPreviewStamp? = ApkPreviewStamp.read(apkFile)): Bitmap? {
        return ZipFile(apkFile).use { zip ->
            // Avoid handing an oversized or corrupt resource table/manifest to Android's parser.
            val manifest = zip.getEntry("AndroidManifest.xml") ?: return null
            if (!validateEntry(zip, manifest, ApkPreviewSafety.MAX_XML_BYTES, checkActive)) return null
            zip.getEntry("resources.arsc")?.let {
                if (!validateEntry(zip, it, ApkPreviewSafety.MAX_TABLE_BYTES, checkActive)) return null
            }
            checkActive()
            if (stamp == null || stamp != ApkPreviewStamp.read(apkFile)) return null
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
            } ?: return null
            val appInfo = info.applicationInfo ?: return null
            val iconId = appInfo.icon
            if (iconId == 0) return null
            appInfo.sourceDir = apkFile.absolutePath
            appInfo.publicSourceDir = apkFile.absolutePath
            checkActive()
            if (stamp != ApkPreviewStamp.read(apkFile)) return null
            val resources = pm.getResourcesForApplication(appInfo)
            val value = TypedValue().also { resources.getValue(iconId, it, true) }
            val path = value.string?.toString()
            // Direct bitmap icons use our own sampling rather than platform full-size inflation.
            if (path != null && isRaster(path)) {
                val entry = zip.getEntry(path) ?: return null
                val bytes = readEntryCapped(zip, entry, MAX_ICON_ENTRY_BYTES, checkActive) ?: return null
                return decodeBoundedBitmap(bytes, checkActive)
            }
            // Keep normal vector/adaptive/layered APK icons. Before native inflation, inspect
            // referenced static XML and raster resources; refuse unresolved or oversized graphs.
            if (!DrawableBudget(resources, zip, checkActive).allow(iconId)) return null
            checkActive()
            if (stamp != ApkPreviewStamp.read(apkFile)) return null
            val drawable = ResourcesCompat.getDrawable(resources, iconId, null) ?: return null
            checkActive()
            drawableToBoundedBitmap(drawable)
        }
    }

    private suspend fun loadFromBundleZip(context: Context, bundleFile: File, checkActive: () -> Unit): Bitmap? {
        ZipFile(bundleFile).use { zip ->
            checkActive()
            val directIcon = zip.getEntry("icon.png")?.takeUnless { it.isDirectory }
                ?: zip.getEntry("icon.webp")?.takeUnless { it.isDirectory }
                ?: zip.entries().asSequence().firstOrNull {
                    checkActive()
                    !it.isDirectory && (it.name.equals("icon.png", true) || it.name.equals("icon.webp", true))
                }
            directIcon?.let {
                val bytes = readEntryCapped(zip, it, MAX_ICON_ENTRY_BYTES, checkActive)
                if (bytes != null) decodeBoundedBitmap(bytes, checkActive)?.let { bitmap -> return bitmap }
            }
            val base = ApkPreviewSafety.chooseBase(zip.entries().asSequence().filter {
                checkActive()
                !it.isDirectory && it.name.endsWith(".apk", ignoreCase = true)
            }.toList()) ?: return null
            if (!ApkPreviewSafety.allowedEntry(base, MAX_BASE_APK_BYTES)) return null
            stageLock.withLock {
                val dir = File(context.cacheDir, "apk_icon_tmp")
                if (!dir.isDirectory && !dir.mkdirs()) return null
                val free = availableStorageBytes(dir)
                if (free <= FREE_STAGE_RESERVE || base.size > free - FREE_STAGE_RESERVE) return null
                val tmpApk = File.createTempFile("icon_", ".apk", dir)
                try {
                    val copied = zip.getInputStream(base).use { input ->
                        tmpApk.outputStream().buffered().use { output ->
                            ApkPreviewSafety.copyVerified(input, output, base.size, base.crc, MAX_BASE_APK_BYTES, checkActive)
                        }
                    }
                    checkActive()
                    if (!copied || !ApkPreviewSafety.acceptZip(tmpApk, checkActive)) return null
                    return loadFromApkFile(context, tmpApk, checkActive)
                } finally {
                    tmpApk.delete()
                }
            }
        }
    }

    private val discard = object : OutputStream() {
        override fun write(b: Int) = Unit
        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }

    private fun validateEntry(zip: ZipFile, entry: ZipEntry, max: Long, checkActive: () -> Unit): Boolean =
        ApkPreviewSafety.allowedEntry(entry, max) && zip.getInputStream(entry).use { input ->
            ApkPreviewSafety.copyVerified(input, discard, entry.size, entry.crc, max, checkActive)
        }

    private fun readEntryCapped(zip: ZipFile, entry: ZipEntry, max: Long, checkActive: () -> Unit): ByteArray? {
        if (!ApkPreviewSafety.allowedEntry(entry, max)) return null
        val output = ByteArrayOutputStream(entry.size.toInt())
        val valid = zip.getInputStream(entry).use {
            ApkPreviewSafety.copyVerified(it, output, entry.size, entry.crc, max, checkActive)
        }
        return if (valid) output.toByteArray() else null
    }

    private fun bounds(bytes: ByteArray): BitmapFactory.Options =
        BitmapFactory.Options().apply {
            inJustDecodeBounds = true
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, this)
        }

    private fun decodeBoundedBitmap(bytes: ByteArray, checkActive: () -> Unit): Bitmap? {
        checkActive()
        val bounds = bounds(bytes)
        val sample = ApkPreviewSafety.bitmapSample(bounds.outWidth, bounds.outHeight) ?: return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = false
        }
        val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        try {
            checkActive()
            if (raw.width > 2 * ICON_PX || raw.height > 2 * ICON_PX || raw.allocationByteCount > 4 * 4 * ICON_PX * ICON_PX) return null
            val longest = maxOf(raw.width, raw.height)
            val width = (raw.width.toLong() * ICON_PX / longest).toInt().coerceAtLeast(1)
            val height = (raw.height.toLong() * ICON_PX / longest).toInt().coerceAtLeast(1)
            val icon = createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(icon)
            val left = (ICON_PX - width) / 2
            val top = (ICON_PX - height) / 2
            canvas.drawBitmap(raw, null, android.graphics.Rect(left, top, left + width, top + height),
                android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
            return icon
        } finally {
            raw.recycle()
        }
    }

    private fun drawableToBoundedBitmap(drawable: Drawable): Bitmap {
        val bitmap = createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, ICON_PX, ICON_PX)
        drawable.draw(canvas)
        return bitmap
    }

    private fun isRaster(path: String): Boolean =
        path.substringAfterLast('.').lowercase() in setOf("png", "webp", "jpeg", "jpg", "bmp", "gif", "avif")

    /** Static drawable graph only. Never inflate arbitrary XML tag classes or unbounded raster
     * references. All framework parsing remains subject to Android's own parser validation.
     */
    private class DrawableBudget(val resources: Resources, val zip: ZipFile, val checkActive: () -> Unit) {
        private val active = HashSet<Int>()
        private val checked = HashSet<Int>()
        private var remaining = 8L * 1024 * 1024
        private var remainingPixels = 2L * 1024 * 1024
        private var nodes = 0
        private var attributes = 0

        fun allow(id: Int): Boolean = visit(id, 0)

        private fun visit(id: Int, depth: Int): Boolean {
            checkActive()
            if (id in checked) return true
            if (depth > 8 || checked.size + active.size >= 32 || !active.add(id)) return false
            try {
                val v = TypedValue()
                resources.getValue(id, v, true)
                val path = v.string?.toString()
                val safe = when {
                    v.type == TypedValue.TYPE_ATTRIBUTE || v.type == TypedValue.TYPE_REFERENCE -> false
                    v.type != TypedValue.TYPE_STRING ->
                        v.type in TypedValue.TYPE_FLOAT..TypedValue.TYPE_FRACTION ||
                            v.type in TypedValue.TYPE_FIRST_INT..TypedValue.TYPE_LAST_INT ||
                            v.type == TypedValue.TYPE_NULL
                    path.isNullOrEmpty() -> false
                    // System resources are outside the supplied APK.
                    id ushr 24 == 1 && resources.getResourcePackageName(id) == "android" ->
                        TypedValue().let { system ->
                            Resources.getSystem().getValue(id, system, true)
                            system.type == v.type && system.string?.toString() == path && system.density == v.density
                        }
                    else -> {
                        val entry = zip.getEntry(path) ?: return false
                        val max = if (path.endsWith(".xml", true)) ApkPreviewSafety.MAX_XML_BYTES else MAX_ICON_ENTRY_BYTES
                        if (entry.size <= 0 || entry.size > remaining) return false
                        remaining -= entry.size
                        when {
                            path.endsWith(".xml", true) -> validateEntry(zip, entry, max, checkActive) && inspectXml(id, depth)
                            isRaster(path) -> {
                                val data = readEntryCapped(zip, entry, max, checkActive) ?: return false
                                val b = bounds(data)
                                // Platform resource density scaling could otherwise multiply the size again.
                                val sourceDensity = if (v.density == 0) 160 else v.density
                                val targetDensity = resources.displayMetrics.densityDpi.coerceAtLeast(1)
                                fun scaled(n: Int): Int = if (v.density == TypedValue.DENSITY_NONE) n else
                                    (n.toLong() * maxOf(sourceDensity, targetDensity) / sourceDensity).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
                                val w = scaled(b.outWidth)
                                val h = scaled(b.outHeight)
                                val pixels = maxOf(b.outWidth.toLong() * b.outHeight, w.toLong() * h)
                                if (!ApkPreviewSafety.allowNativeRaster(b.outWidth, b.outHeight) ||
                                    !ApkPreviewSafety.allowNativeRaster(w, h) || pixels > remainingPixels) false
                                else { remainingPixels -= pixels; true }
                            }
                            else -> false
                        }
                    }
                }
                if (safe) checked.add(id)
                return safe
            } finally {
                active.remove(id)
            }
        }

        private fun inspectXml(id: Int, depth: Int): Boolean = resources.getXml(id).use { parser ->
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                checkActive()
                if (event == XmlPullParser.START_TAG) {
                    if (++nodes > 2048 || parser.depth > 24 || parser.name !in SAFE_TAGS) return false
                    attributes += parser.attributeCount
                    if (attributes > 8192) return false
                    for (i in 0 until parser.attributeCount) {
                        if ((parser.getAttributeValue(i)?.length ?: 0) > 32_768) return false
                        val ref = parser.getAttributeResourceValue(i, 0)
                        if (ref != 0 && !visit(ref, depth + 1)) return false
                    }
                }
                event = parser.next()
            }
            true
        }

        private companion object {
            val SAFE_TAGS = setOf("adaptive-icon", "background", "foreground", "monochrome",
                "vector", "group", "path", "clip-path", "aapt:attr", "attr",
                "layer-list", "item", "inset", "bitmap", "shape", "solid", "stroke",
                "corners", "padding", "size", "gradient", "selector")
        }
    }
}
