@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalFoundationApi::class
)

package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.bestEffort
import android.content.ClipData
import android.net.Uri
import android.view.View
import androidx.compose.foundation.draganddrop.dragAndDropSource
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragAndDropTransferData
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import com.kerneldroid.karchiver.data.safeFileProviderUri

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.kerneldroid.karchiver.data.FileItem
import java.io.File

@Composable
internal fun rememberUriDropTarget(
    targetDir: File,
    onHoverChanged: (Boolean) -> Unit = {},
    onDropUris: (List<Uri>, File, () -> Unit) -> Unit
): DragAndDropTarget {
    val context = LocalContext.current
    val latestTargetDir = rememberUpdatedState(targetDir)
    val latestOnDrop = rememberUpdatedState(onDropUris)
    val latestHover = rememberUpdatedState(onHoverChanged)
    return remember(context) {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) {
                latestHover.value(true)
            }

            override fun onExited(event: DragAndDropEvent) {
                latestHover.value(false)
            }

            override fun onEnded(event: DragAndDropEvent) {
                latestHover.value(false)
            }

            override fun onDrop(event: DragAndDropEvent): Boolean {
                latestHover.value(false)
                val androidEvent = event.toAndroidDragEvent()
                val clipData = androidEvent.clipData ?: return false
                val uris = buildList {
                    for (i in 0 until clipData.itemCount) {
                        clipData.getItemAt(i)?.uri?.let { add(it) }
                    }
                }
                if (uris.isEmpty()) return false
                val activity = findHostActivity(context)
                val dropPermissions = runCatching { activity?.requestDragAndDropPermissions(androidEvent) }.getOrNull()
                val release = { bestEffort { dropPermissions?.release() } }
                return try {
                    latestOnDrop.value(uris, latestTargetDir.value, release)
                    true
                } catch (_: Exception) {
                    release()
                    false
                }
            }
        }
    }
}

private tailrec fun findHostActivity(ctx: android.content.Context): android.app.Activity? = when (ctx) {
    is android.app.Activity -> ctx
    is android.content.ContextWrapper -> findHostActivity(ctx.baseContext)
    else -> null
}

internal fun Modifier.desktopFileDragSource(
    context: android.content.Context,
    item: FileItem,
    enabled: Boolean
): Modifier {
    if (!enabled || item.isDirectory) {
        return this
    }
    return this.dragAndDropSource(
        transferData = {
            val uri = runCatching {
                safeFileProviderUri(context, item.file)
            }.getOrNull() ?: return@dragAndDropSource null
            DragAndDropTransferData(
                clipData = ClipData.newUri(context.contentResolver, item.name, uri),
                flags = View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ
            )
        }
    )
}
