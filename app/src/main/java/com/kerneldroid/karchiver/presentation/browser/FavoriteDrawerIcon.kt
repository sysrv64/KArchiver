package com.kerneldroid.karchiver.presentation.browser

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.FormatRegistry
import com.kerneldroid.karchiver.presentation.components.Icon
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Stat once off Main; never decode a stale favorite, link, or non-regular file. */
internal fun favoriteIconItem(file: File): FileItem? = try {
    val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    if (!attrs.isDirectory && !attrs.isRegularFile) null else FileItem(
        file = file,
        isDirectory = attrs.isDirectory,
        extension = if (attrs.isDirectory) "" else file.extension.lowercase(),
        size = if (attrs.isDirectory) 0 else attrs.size(),
        lastModified = attrs.lastModifiedTime().toMillis()
    )
} catch (_: IOException) {
    null
} catch (_: SecurityException) {
    null
}

@Composable
internal fun FavoriteDrawerIcon(
    path: String, tint: Color, demoFolder: Boolean, visible: Boolean,
    revision: Long, resumeRevision: Int, knownDirectory: Boolean
) {
    Box(Modifier.size(24.dp).clip(RoundedCornerShape(4.dp)), contentAlignment = Alignment.Center) {
        val fallback: @Composable () -> Unit = {
            val file = remember(path) { File(path) }
            if (knownDirectory) FolderIcon(file.name, tint = tint) else {
                Icon(remember(file) { FormatRegistry.forExtension(file.extension).icon }, null, tint = tint)
            }
        }
        if (demoFolder) {
            FolderIcon(path, tint = tint)
        } else if (visible) {
            val readAccess = LocalGlimpseReadAccess.current
            key(path, revision, resumeRevision, readAccess) {
                val item by produceState<FileItem?>(null) {
                    value = withContext(Dispatchers.IO) {
                        val file = File(path)
                        if (readAccess?.handles(file) == true) readAccess.itemFor(file) else favoriteIconItem(file)
                    }
                }
                val source = item
                if (source != null) FileLeadingContent(source, tint, Modifier, enableThumbnails = true)
                else fallback()
            }
        } else {
            fallback()
        }
    }
}
