package com.kerneldroid.karchiver.presentation.browser

import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.maxBitmapSize
import coil3.size.Size as CoilSize
import coil3.video.videoFramePercent
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.FormatCategory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.Icon

val LocalApkSvgPreviews = compositionLocalOf { true }
val LocalQuickIconSelect = compositionLocalOf { false }

internal enum class FolderGlyph { DOWNLOAD, MUSIC, BOOK, IMAGE, CAMERA, PLAY, TEXT, ANDROID, TRASH }

internal fun thematicFolderSymbol(folderName: String): FolderGlyph? =
    when (folderName.trim().lowercase()) {
        "download", "downloads" -> FolderGlyph.DOWNLOAD
        "music", "audio", "podcasts", "recordings", "ringtones", "alarms", "notifications" -> FolderGlyph.MUSIC
        "audiobooks" -> FolderGlyph.BOOK
        "pictures", "screenshots", "photos" -> FolderGlyph.IMAGE
        "dcim", "camera" -> FolderGlyph.CAMERA
        "movies", "video", "videos" -> FolderGlyph.PLAY
        "documents", "docs" -> FolderGlyph.TEXT
        "android" -> FolderGlyph.ANDROID
        ".trash-storage", ".karchiver-trash", "trash" -> FolderGlyph.TRASH
        else -> null
    }

@Composable
internal fun FolderIcon(
    name: String,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    iconModifier: Modifier = Modifier
) {
    val glyph = thematicFolderSymbol(name)
    if (glyph == null) Icon(AppSymbols.Folder, null, iconModifier, tint = tint)
    else CategoryFolder(glyph, tint, iconModifier)
}

@Composable
private fun CategoryFolder(glyph: FolderGlyph, tint: Color, iconModifier: Modifier = Modifier) {
    val ink = if (tint == MaterialTheme.colorScheme.onPrimary) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.surfaceContainerHighest
    // Match the default 24.dp Material icon size so thematic folders align with plain folders
    // while still honoring larger explicit sizes (e.g. 26.dp in grid view).
    Box(iconModifier.size(24.dp), contentAlignment = Alignment.Center) {
        Icon(AppSymbols.Folder, null, Modifier.fillMaxSize(), tint = tint)
        val badge = Modifier.offset(y = 1.dp).size(11.dp)
        val symbol = when (glyph) {
            FolderGlyph.DOWNLOAD -> AppSymbols.Download
            FolderGlyph.IMAGE -> AppSymbols.Image
            FolderGlyph.ANDROID -> AppSymbols.Android
            FolderGlyph.TRASH -> AppSymbols.Delete
            else -> null
        }
        if (symbol != null) {
            Icon(symbol, null, badge, tint = ink)
        } else {
            Canvas(badge) {
                val u = size.width / 14f
                fun point(x: Int, y: Int) = Offset(x * u, y * u)
                fun line(x: Int, y: Int, endX: Int, endY: Int) =
                    drawLine(ink, point(x, y), point(endX, endY), 1.6f * u, StrokeCap.Round)
                when (glyph) {
                    FolderGlyph.TEXT -> {
                        line(2, 4, 12, 4)
                        line(2, 7, 12, 7)
                        line(2, 10, 8, 10)
                    }
                    FolderGlyph.MUSIC -> {
                        drawCircle(ink, 2.6f * u, point(5, 10))
                        line(7, 10, 7, 2)
                        line(7, 2, 11, 3)
                    }
                    FolderGlyph.BOOK -> {
                        for (x in listOf(2, 7)) {
                            line(x, 3, x, 11)
                            line(x, 3, x + 5, 3)
                            line(x, 11, x + 5, 11)
                        }
                        line(12, 3, 12, 11)
                    }
                    FolderGlyph.CAMERA -> {
                        drawRect(ink, point(1, 4), Size(12 * u, 8 * u), style = Stroke(1.4f * u))
                        line(5, 2, 9, 2)
                        drawCircle(ink, 2.4f * u, point(7, 8), style = Stroke(1.4f * u))
                    }
                    FolderGlyph.PLAY -> drawPath(Path().apply {
                        moveTo(4 * u, 2 * u)
                        lineTo(12 * u, 7 * u)
                        lineTo(4 * u, 12 * u)
                        close()
                    }, ink)
                    else -> Unit
                }
            }
        }
    }
}

@Composable
internal fun LibraryPreview(item: FileItem, available: Boolean = true) {
    Box(
        Modifier.size(40.dp).clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center
    ) {
        val glimpse = LocalApkSvgPreviews.current
        val svg = item.extension.equals("svg", ignoreCase = true)
        val canPreview = available && (
            item.canShowThumbnail && (!svg || glimpse) || item.isApkBundle && glimpse
        )
        val isAppFolder = available && glimpse && item.isDirectory &&
            InstalledAppIconSafety.extractAndroidAppFolderPackage(item.file) != null
        // History and Trash carry event timestamps rather than actual file
        // mtimes. Resolve the real file metadata off Main before using a
        // shared thumbnail cache; Recents uses the same preview path.
        val readAccess = LocalGlimpseReadAccess.current
        key(item.file, item.size, item.lastModified, canPreview, isAppFolder, readAccess) {
            val source by produceState<FileItem?>(initialValue = null) {
                if (canPreview) value = withContext(Dispatchers.IO) {
                    if (readAccess?.handles(item.file) == true) {
                        return@withContext readAccess.itemFor(item.file)?.takeUnless { it.isDirectory }
                    }
                    try {
                        val attrs = Files.readAttributes(item.file.toPath(), BasicFileAttributes::class.java)
                        if (attrs.isRegularFile) item.copy(
                            size = attrs.size(),
                            lastModified = attrs.lastModifiedTime().toMillis()
                        ) else null
                    } catch (_: IOException) {
                        null
                    } catch (_: SecurityException) {
                        null
                    }
                }
            }
            FileLeadingContent(
                source ?: item, MaterialTheme.colorScheme.onSurfaceVariant, Modifier,
                (canPreview && source != null) || isAppFolder
            )
        }
    }
}

internal val FileItem.isApkBundle: Boolean
    get() = !isDirectory && extension.lowercase() in setOf("apk", "apks", "apkm", "xapk")

internal val FileItem.canShowThumbnail: Boolean
    get() = !isDirectory && when (format.category) {
        FormatCategory.IMAGE, FormatCategory.VIDEO -> true
        else -> false
    }

@Composable
internal fun FileLeadingContent(
    item: FileItem,
    tint: Color,
    iconModifier: Modifier,
    enableThumbnails: Boolean
) {
    val apkSvgEnabled = LocalApkSvgPreviews.current
    if (item.isDirectory) {
        if (apkSvgEnabled && enableThumbnails) {
            val appPackage = remember(item.file.absolutePath) {
                InstalledAppIconSafety.extractAndroidAppFolderPackage(item.file)
            }
            if (appPackage != null) {
                val context = LocalContext.current
                val configuration = Configuration(LocalConfiguration.current)
                key(appPackage, configuration, context) {
                    val appBitmap by produceState<Bitmap?>(initialValue = null) {
                        value = InstalledAppIconLoader.load(context, appPackage)
                    }
                    val bitmap = appBitmap
                    if (bitmap == null) {
                        FolderIcon(item.name, tint, iconModifier)
                    } else {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(3.dp)
                                .clip(CircleShape)
                        )
                    }
                }
                return
            }
        }
        FolderIcon(item.name, tint, iconModifier)
        return
    }
    val fallback: @Composable () -> Unit = { Icon(item.format.icon, null, iconModifier, tint = tint) }
    if (!enableThumbnails) return fallback()
    val context = LocalContext.current
    val path = item.file.absolutePath
    val readAccess = LocalGlimpseReadAccess.current
    val svg = item.extension.equals("svg", ignoreCase = true)
    val isPackage = apkSvgEnabled && item.isApkBundle
    if (readAccess?.handles(item.file) == true &&
        (isPackage || (item.canShowThumbnail && (!svg || apkSvgEnabled)))
    ) {
        // The file was listed through another authorized actor. Do not ask Coil or the
        // package parser to reopen an inaccessible path as the app UID.
        val configuration = Configuration(LocalConfiguration.current)
        key(path, item.lastModified, item.size, readAccess, configuration, context) {
            val bitmap by produceState<Bitmap?>(initialValue = null) {
                value = readAccess.load(context, item)
            }
            val image = bitmap
            if (image == null) fallback() else Image(
                bitmap = image.asImageBitmap(), contentDescription = null,
                contentScale = if (isPackage) ContentScale.Fit else ContentScale.Crop,
                modifier = if (isPackage) Modifier.fillMaxSize().padding(3.dp).clip(RoundedCornerShape(8.dp))
                    else Modifier.fillMaxSize()
            )
        }
        return
    }
    if (apkSvgEnabled && item.isApkBundle) {
        // produceState retains its value across producer-key changes. Key the
        // whole subtree so an old file's bitmap cannot survive a new identity.
        val configuration = Configuration(LocalConfiguration.current)
        key(path, item.lastModified, item.size, configuration, context) {
            val apkBitmap by produceState<Bitmap?>(initialValue = null) {
                value = ApkIconLoader.load(context, item.file)
            }
            val bitmap = apkBitmap
            if (bitmap == null) fallback() else Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(3.dp)
                    .clip(RoundedCornerShape(8.dp))
            )
        }
        return
    }
    val isSvg = item.extension.equals("svg", ignoreCase = true)
    if (item.canShowThumbnail && (!isSvg || apkSvgEnabled) &&
        (!isSvg || item.size in 1..SvgPreviewSafety.MAX_BYTES.toLong())) {
        // Replace both request and success-state atomically when metadata changes.
        // Explicit cache identity includes size as well as mtime, unlike the
        // default file key. No loading callback belongs to a new row.
        key(path, item.lastModified, item.size, item.format.category, isSvg, context) {
            var loaded by remember { androidx.compose.runtime.mutableStateOf(false) }
            if (!loaded) fallback()
            val request = remember {
                ImageRequest.Builder(context)
                    .data(item.file)
                    .memoryCacheKey(thumbnailMemoryKey(path, item.lastModified, item.size, isSvg))
                    .maxBitmapSize(CoilSize(THUMBNAIL_PX, THUMBNAIL_PX))
                    .apply {
                        if (isSvg) {
                            size(THUMBNAIL_PX, THUMBNAIL_PX)
                            decoderFactory(glimpseSvgDecoder)
                        }
                        if (item.format.category == FormatCategory.VIDEO) videoFramePercent(0.5)
                    }
                    .build()
            }
            AsyncImage(
                model = request,
                onLoading = { loaded = false },
                onSuccess = { loaded = true },
                onError = { loaded = false },
                contentDescription = null,
                contentScale = ContentScale.Crop,
                error = ColorPainter(Color.Transparent),
                fallback = ColorPainter(Color.Transparent),
                modifier = Modifier.fillMaxSize()
            )
        }
    } else fallback()
}

private const val THUMBNAIL_PX = 192
