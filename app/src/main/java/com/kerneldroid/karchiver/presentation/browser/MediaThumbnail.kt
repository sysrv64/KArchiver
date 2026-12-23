package com.kerneldroid.karchiver.presentation.browser

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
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
import com.kerneldroid.karchiver.data.FormatRegistry
import com.kerneldroid.karchiver.presentation.components.AppSymbol
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.Icon

val LocalThematicIcons = compositionLocalOf { true }
val LocalApkSvgPreviews = compositionLocalOf { true }
val LocalQuickIconSelect = compositionLocalOf { false }

internal fun thematicFolderSymbol(folderName: String): AppSymbol? =
    when (folderName.trim().lowercase()) {
        "download", "downloads" -> AppSymbols.Download
        "music", "audio", "podcasts", "audiobooks", "recordings", "ringtones", "alarms", "notifications" -> AppSymbols.AudioFile
        "pictures", "dcim", "screenshots", "camera", "photos" -> AppSymbols.Image
        "movies", "video", "videos" -> AppSymbols.VideoFile
        "documents", "docs" -> AppSymbols.Description
        "android" -> AppSymbols.Android
        ".trash-storage", "trash" -> AppSymbols.Delete
        else -> null
    }

/** Resolves folder category icons (when thematic icons are enabled) and file format icons consistently across screens. */
@Composable
fun rememberEntrySymbol(name: String, isDirectory: Boolean): AppSymbol {
    val thematicEnabled = LocalThematicIcons.current
    return remember(name, isDirectory, thematicEnabled) {
        if (isDirectory) {
            if (thematicEnabled) thematicFolderSymbol(name) ?: AppSymbols.Folder else AppSymbols.Folder
        } else {
            FormatRegistry.forExtension(name.substringAfterLast('.', "")).icon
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
    val thematicEnabled = LocalThematicIcons.current
    val apkSvgEnabled = LocalApkSvgPreviews.current
    val resolvedSymbol = if (item.isDirectory) {
        if (thematicEnabled) thematicFolderSymbol(item.name) ?: AppSymbols.Folder else AppSymbols.Folder
    } else {
        item.format.icon
    }
    Icon(
        resolvedSymbol,
        null,
        tint = tint,
        modifier = iconModifier
    )
    if (!enableThumbnails) return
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
        val request = remember(item.file, item.format.category) {
            val builder = ImageRequest.Builder(context).data(item.file)
            if (item.format.category == FormatCategory.VIDEO) builder.videoFramePercent(0.5)
            builder.build()
        }
        AsyncImage(
            model = request,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            error = ColorPainter(Color.Transparent),
            fallback = ColorPainter(Color.Transparent),
            modifier = Modifier.fillMaxSize()
        )
    }
}
