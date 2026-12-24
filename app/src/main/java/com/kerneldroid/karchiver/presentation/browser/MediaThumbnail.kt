package com.kerneldroid.karchiver.presentation.browser

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.video.videoFramePercent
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
        ".trash-storage", "trash" -> FolderGlyph.TRASH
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
    else CategoryFolder(glyph, tint)
}

@Composable
private fun CategoryFolder(glyph: FolderGlyph, tint: Color) {
    val ink = if (tint == MaterialTheme.colorScheme.onPrimary) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.surfaceContainerHighest
    Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
        Icon(AppSymbols.Folder, null, Modifier.fillMaxSize(), tint = tint)
        val badge = Modifier.offset(y = 1.5.dp).size(14.dp)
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
        androidx.compose.runtime.key(item.file, item.size, item.lastModified) {
            FileLeadingContent(item, MaterialTheme.colorScheme.onSurfaceVariant, Modifier, available)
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
        FolderIcon(item.name, tint, iconModifier)
        return
    }
    val fallback: @Composable () -> Unit = { Icon(item.format.icon, null, iconModifier, tint = tint) }
    if (!enableThumbnails) return fallback()
    val context = LocalContext.current
    if (apkSvgEnabled && item.isApkBundle) {
        val apkBitmap by produceState<Bitmap?>(
            initialValue = ApkIconLoader.peek(item.file.absolutePath, item.lastModified, item.size),
            key1 = item.file.absolutePath,
            key2 = item.lastModified
        ) {
            if (value == null) {
                value = ApkIconLoader.load(context, item.file)
            }
        }
        if (apkBitmap == null) fallback()
        apkBitmap?.let { bmp ->
            Image(
                bitmap = bmp.asImageBitmap(),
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
    if (item.canShowThumbnail && (!isSvg || apkSvgEnabled)) {
        var loaded by remember(item.file, item.lastModified, item.size) { androidx.compose.runtime.mutableStateOf(false) }
        if (!loaded) fallback()
        val request = remember(item.file, item.format.category, item.lastModified, item.size) {
            val builder = ImageRequest.Builder(context).data(item.file)
            if (item.format.category == FormatCategory.VIDEO) builder.videoFramePercent(0.5)
            builder.build()
        }
        AsyncImage(
            model = request,
            onSuccess = { loaded = true },
            onError = { loaded = false },
            contentDescription = null,
            contentScale = ContentScale.Crop,
            error = ColorPainter(Color.Transparent),
            fallback = ColorPainter(Color.Transparent),
            modifier = Modifier.fillMaxSize()
        )
    } else fallback()
}
