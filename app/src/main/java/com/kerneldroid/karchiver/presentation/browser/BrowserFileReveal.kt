package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.FileItem
import java.io.File

/** Presentation-only reveal. It never selects a file or persists a filter change. */
data class BrowserFileReveal(val path: String, val revision: Long, val pending: Boolean = true) {
    internal fun matches(item: FileItem, directory: File): Boolean =
        !item.isDirectory && item.file.absolutePath == path && item.file.parentFile == directory
}

internal fun List<FileItem>.hasRevealFile(file: File): Boolean =
    file.isAbsolute && file.parentFile != null && any {
        !it.isDirectory && it.file.absolutePath == file.absolutePath
    }

internal fun BrowserFileReveal.lazyIndex(
    items: List<FileItem>,
    directory: File,
    hasHeader: Boolean,
    hasParentRow: Boolean
): Int {
    val index = items.indexOfFirst { matches(it, directory) }
    if (index < 0) return -1
    return index + (if (hasHeader) 1 else 0) + (if (hasParentRow) 1 else 0)
}

internal fun BrowserFileReveal?.afterCompletion(revision: Long, found: Boolean): BrowserFileReveal? =
    if (this == null || this.revision != revision || !pending) this
    else if (found) copy(pending = false) else null
