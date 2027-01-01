package com.kerneldroid.karchiver.presentation.browser

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.compose.runtime.compositionLocalOf
import coil3.SingletonImageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.maxBitmapSize
import coil3.size.Size
import coil3.toBitmap
import coil3.video.videoFramePercent
import com.kerneldroid.karchiver.data.availableStorageBytes
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.FormatCategory
import com.kerneldroid.karchiver.data.elevation.ElevatedPolicy
import com.kerneldroid.karchiver.data.elevation.ElevatedScopes
import com.kerneldroid.karchiver.data.elevation.RootEngine
import com.kerneldroid.karchiver.data.elevation.RootStatus
import com.kerneldroid.karchiver.data.elevation.ShizukuEngine
import com.kerneldroid.karchiver.data.elevation.NightzukuEngine
import com.kerneldroid.karchiver.data.elevation.elevationEngineFor
import com.kerneldroid.karchiver.data.elevation.isAndroidDataOrObbPath
import com.kerneldroid.karchiver.data.elevation.protectedPreviewPath
import com.kerneldroid.karchiver.data.storage.AppVolume
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal val LocalGlimpseReadAccess = compositionLocalOf<GlimpseReadAccess?> { null }

private const val THUMB_PX = 192
private val protectedPreviewGate = Semaphore(2)

/** Authorization snapshot is also the Compose request key; a revoked route never reuses
 * another route's cached thumbnail. Provider/elevated previews deliberately skip shared caches. */
internal data class GlimpseReadAccess(
    private val vm: BrowserViewModel,
    val elevationMode: String,
    val scopes: ElevatedScopes,
    val grants: Map<String, Uri>,
    val volumes: List<AppVolume>,
    val forcedSaf: Set<String>,
    val autoSaf: Boolean,
    val brokerReady: Boolean,
    val revision: Long
) {
    private val repo get() = vm.repository

    private fun forced(file: File): Boolean = volumes.any {
        it.id in forcedSaf && (file.absolutePath == it.root.absolutePath ||
            file.absolutePath.startsWith(it.root.absolutePath.trimEnd('/') + "/"))
    }

    fun handles(file: File): Boolean = isAndroidDataOrObbPath(file.absolutePath) || forced(file)

    private fun brokerIsReady(): Boolean = when (elevationMode) {
        "shizuku" -> ShizukuEngine.status.value == ShizukuEngine.ShizukuStatus.Ready
        "nightzuku" -> NightzukuEngine.status.value == NightzukuEngine.NightzukuStatus.Ready
        "root" -> RootEngine.status.value == RootStatus.Available
        else -> false
    }

    private fun current(): Boolean =
        vm.state.value.elevationMode == elevationMode && vm.safGrants.value == grants &&
            vm.forcedSaf.value == forcedSaf && vm.safAutoFallback.value == autoSaf &&
            ElevatedPolicy.currentScopes() == scopes && brokerIsReady() == brokerReady

    private fun elevated(file: File) = elevationEngineFor(elevationMode)?.takeIf {
        current() && brokerReady && !forced(file) && isAndroidDataOrObbPath(file.absolutePath) &&
            repo.canUseElevatedForPath(file.absolutePath, write = false)
    }

    suspend fun itemFor(file: File): FileItem? = withContext(Dispatchers.IO) {
        suspend fun fromSaf(): FileItem? =
            file.parentFile?.let { parent ->
                repo.safBridge?.itemsFor(parent, volumes, requireFileSizes = true)?.firstOrNull {
                    it.file.absolutePath == file.absolutePath
                }
            }
        if (forced(file)) return@withContext if (current()) fromSaf() else null
        favoriteIconItem(file)?.let { return@withContext it }
        if (!handles(file) || !current()) return@withContext null
        val stat = elevated(file)?.stat(file.absolutePath)
        if (stat != null && stat.file.absolutePath == file.absolutePath) {
            return@withContext FileItem(
                file = file, isDirectory = stat.isDirectory,
                extension = if (stat.isDirectory) "" else file.extension.lowercase(),
                size = stat.size, lastModified = stat.modified
            )
        }
        if (autoSaf && current()) fromSaf() else null
    }

    suspend fun load(context: Context, item: FileItem): Bitmap? = withContext(Dispatchers.IO) {
        protectedPreviewGate.withPermit {
            if (!current() || item.isDirectory || !handles(item.file)) return@withPermit null
            val job = currentCoroutineContext()
            val check = {
                job.ensureActive()
                if (!current()) throw CancellationException("Preview authorization changed")
            }
            val file = item.file
            val ext = file.extension.lowercase()
            if (!Regex("[a-z0-9]{1,16}").matches(ext)) return@withPermit null
            val svg = ext == "svg"
            val video = item.format.category == FormatCategory.VIDEO
            val limit = when {
                svg -> SvgPreviewSafety.MAX_BYTES.toLong()
                item.isApkBundle -> GLIMPSE_MAX_PACKAGE
                video -> GLIMPSE_MAX_VIDEO_STAGE
                else -> GLIMPSE_MAX_IMAGE
            }
            if (!video && item.size > limit) return@withPermit null
            suspend fun stagedDecode(staged: File): Bitmap? {
                check()
                if (item.isApkBundle) return ApkIconLoader.load(context, staged, cacheResult = false)
                val request = ImageRequest.Builder(context).data(staged)
                    .size(THUMB_PX, THUMB_PX)
                    .maxBitmapSize(Size(THUMB_PX, THUMB_PX))
                    .memoryCachePolicy(CachePolicy.DISABLED).diskCachePolicy(CachePolicy.DISABLED)
                    .networkCachePolicy(CachePolicy.DISABLED)
                    .apply {
                        if (svg) decoderFactory(glimpseSvgDecoder)
                        if (video) videoFramePercent(0.5)
                    }.build()
                val result = SingletonImageLoader.get(context).execute(request) as? SuccessResult ?: return null
                return result.image.toBitmap()
            }
            suspend fun stage(copy: suspend (File) -> Boolean): Bitmap? {
                val cache = File(context.cacheDir, "glimpse-private")
                if (!cache.isDirectory && !cache.mkdirs()) return null
                val dir = Files.createTempDirectory(cache.toPath(), "preview-").toFile()
                val staged = File(dir, "preview.$ext")
                try {
                    check()
                    if (!copy(staged) || staged.length() !in 1..limit) return null
                    return stagedDecode(staged)
                } finally {
                    dir.deleteRecursively()
                }
            }
            suspend fun fromDescriptor(pfd: ParcelFileDescriptor): Bitmap? = pfd.use {
                check()
                val state = Os.fstat(pfd.fileDescriptor)
                if (!OsConstants.S_ISREG(state.st_mode) || state.st_size <= 0L) return@use null
                // The authorized broker pinned the named path components itself.
                // Do not compare procfs aliases across Android mount namespaces.
                val expectedSize = state.st_size
                if (item.size > 0L && expectedSize != item.size) return@use null
                if (video && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    videoFrame(pfd)?.let { return@use it }
                }
                if (expectedSize > limit || expectedSize > availableStorageBytes(context.cacheDir) - 16L * 1024 * 1024) return@use null
                stage { staged ->
                    ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(pfd.fileDescriptor)).use { input ->
                        staged.outputStream().buffered().use { out ->
                            copyGlimpseBytes(input, out, expectedSize, limit, check)
                        }
                    }
                }
            }
            suspend fun attempt(block: suspend () -> Bitmap?): Bitmap? = try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            var received: Bitmap? = null
            try {
                check()
                // Normal app-owned files need no provider or privileged access.
                // The app may not be able to canonicalize Android/data; the
                // authorized broker verifies that exact path using its own UID.
                val canonical = runCatching { file.canonicalFile }.getOrElse { file.absoluteFile }
                val protectedSource = protectedPreviewPath(canonical.absolutePath, android.os.Process.myUid())
                if (!forced(file) && file.canRead() && canonical.isFile && canonical == file) {
                    received = attempt {
                        val raw = Os.open(file.absolutePath, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK, 0)
                        val direct = try { ParcelFileDescriptor.dup(raw) } finally { Os.close(raw) }
                        fromDescriptor(direct)
                    }
                }
                // SAF retains the user's existing tree boundary; the provider itself owns the FD.
                if (received == null && (autoSaf || forced(file)) && current()) {
                    received = attempt {
                        val descriptor = repo.safBridge?.openReadFdFor(file, volumes) ?: return@attempt null
                        fromDescriptor(descriptor)
                    }
                }
                if (received == null && protectedSource && !forced(file)) {
                    val engine = elevated(canonical)
                    if (engine == RootEngine) {
                        if (item.size in 1..limit &&
                            item.size <= availableStorageBytes(context.cacheDir) - 16L * 1024 * 1024
                        ) {
                            received = attempt {
                                stage { staged -> RootEngine.stageGlimpseFile(canonical, staged, limit) }
                            }
                        }
                    } else if (engine != null) {
                        received = attempt {
                            val pfd = engine.openPreviewFd(canonical.absolutePath) ?: return@attempt null
                            fromDescriptor(pfd)
                        }
                    }
                }
                check()
                received
            } catch (e: CancellationException) {
                received?.recycle()
                throw e
            } catch (_: Exception) {
                received?.recycle()
                null
            } catch (_: OutOfMemoryError) {
                null
            }
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.O_MR1)
    private fun videoFrame(pfd: ParcelFileDescriptor): Bitmap? {
        return try {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(pfd.fileDescriptor)
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: return null
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: return null
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: return null
            if (w <= 0 || h <= 0 || duration <= 0) return null
            val longest = maxOf(w, h).toLong()
            val width = (w.toLong() * THUMB_PX / longest).toInt().coerceAtLeast(1)
            val height = (h.toLong() * THUMB_PX / longest).toInt().coerceAtLeast(1)
            retriever.getScaledFrameAtTime(
                duration.coerceAtMost(Long.MAX_VALUE / 1000) * 500L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                width, height
            )
        } finally {
            retriever.release()
        }
        } catch (_: Exception) { null }
    }
}
