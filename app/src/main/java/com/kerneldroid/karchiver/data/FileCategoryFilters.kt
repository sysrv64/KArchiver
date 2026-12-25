package com.kerneldroid.karchiver.data

/**
 * Shared quick-filter categories and size thresholds used by single-line filter chip strips
 * across Browser, Recents, Trash, and History without duplicating global Sort & View filters.
 */
object FileCategoryFilters {
    const val DAY_MILLIS = 24L * 60L * 60L * 1000L
    const val LARGE_FILE_BYTES = 10L * 1024L * 1024L

    val ApkExtensions = setOf("apk", "xapk", "apkm", "apks")
    val DocumentExtensions = setOf(
        "pdf", "txt", "md", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
        "csv", "json", "xml", "rtf", "epub", "log", "odt", "ods"
    )
    val MediaExtensions = setOf(
        "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif",
        "mp4", "mkv", "mov", "webm", "avi", "m4v", "3gp",
        "mp3", "m4a", "flac", "wav", "ogg", "opus", "aac"
    )

    fun isArchive(name: String, isDirectory: Boolean): Boolean =
        !isDirectory && FormatRegistry.isArchiveFile(name)

    fun isApk(extension: String, isDirectory: Boolean): Boolean =
        !isDirectory && extension.lowercase() in ApkExtensions

    fun isDocument(extension: String, isDirectory: Boolean): Boolean =
        !isDirectory && extension.lowercase() in DocumentExtensions

    fun isMedia(extension: String, isDirectory: Boolean): Boolean =
        !isDirectory && extension.lowercase() in MediaExtensions

    fun isLarge(sizeBytes: Long, isDirectory: Boolean): Boolean =
        !isDirectory && sizeBytes >= LARGE_FILE_BYTES
}

enum class BrowserQuickFilter { ARCHIVES, MEDIA, DOCUMENTS, APKS, LARGE }

fun FileItem.matchesQuickFilter(filter: BrowserQuickFilter?): Boolean = when (filter) {
    null -> true
    BrowserQuickFilter.ARCHIVES -> FileCategoryFilters.isArchive(name, isDirectory)
    BrowserQuickFilter.MEDIA -> FileCategoryFilters.isMedia(extension, isDirectory)
    BrowserQuickFilter.DOCUMENTS -> FileCategoryFilters.isDocument(extension, isDirectory)
    BrowserQuickFilter.APKS -> FileCategoryFilters.isApk(extension, isDirectory)
    BrowserQuickFilter.LARGE -> FileCategoryFilters.isLarge(size, isDirectory)
}
