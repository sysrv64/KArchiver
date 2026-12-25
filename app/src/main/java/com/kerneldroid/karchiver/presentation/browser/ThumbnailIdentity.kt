package com.kerneldroid.karchiver.presentation.browser

/** Distinguish revisions and rendering kinds even when the path or mtime is reused. */
internal fun thumbnailMemoryKey(path: String, lastModified: Long, size: Long, isSvg: Boolean): String =
    "thumbnail:${if (isSvg) "svg" else "media"}:$lastModified:$size:$path"
