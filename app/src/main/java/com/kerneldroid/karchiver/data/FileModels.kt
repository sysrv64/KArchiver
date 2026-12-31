package com.kerneldroid.karchiver.data

import java.io.File

data class FileItem(
    val file: File,
    val name: String = file.name,
    val isDirectory: Boolean = file.isDirectory,
    val extension: String = if (file.isDirectory) "" else file.extension.lowercase(),
    val size: Long = if (file.isDirectory) 0 else file.length(),
    val lastModified: Long = file.lastModified(),
    val snippet: String? = null
) {
    val format: FormatInfo = if (isDirectory) FormatInfo.DIRECTORY else FormatRegistry.forExtension(extension)
}

enum class SortBy { NAME, DATE, SIZE, TYPE }

fun isRarArchive(file: File): Boolean = file.extension.lowercase() in setOf("rar", "cbr")

enum class CompressFormat(val extension: String, val label: String, val supportsPassword: Boolean) {
    ZIP("zip", "ZIP", true),
    SEVEN_Z("7z", "7Z", true),
    TAR("tar", "TAR", false),
    TAR_GZ("tar.gz", "TAR.GZ", false),
    TAR_BZ2("tar.bz2", "TAR.BZ2", false),
    TAR_XZ("tar.xz", "TAR.XZ", false),
    TAR_ZST("tar.zst", "TAR.ZST", false),
    RAR("rar", "RAR", true)
}

private val KNOWN_ARCHIVE_SUFFIXES: List<String> = listOf(
    ".tar.gz", ".tar.bz2", ".tar.xz", ".tar.zst", ".tar.lz4",
    ".tar", ".tgz", ".tbz2", ".tbz", ".txz", ".tzst", ".tlz4",
    ".zip", ".cbz", ".7z", ".rar", ".cbr",
    ".gz", ".bz2", ".xz", ".zst", ".lz4"
).sortedByDescending { it.length }

fun nameWithoutArchiveExtension(name: String): String {
    val lower = name.lowercase()
    for (s in KNOWN_ARCHIVE_SUFFIXES) {
        if (lower.endsWith(s) && name.length > s.length) {
            return name.substring(0, name.length - s.length)
        }
    }
    val dot = name.lastIndexOf('.')
    return if (dot > 0 && dot < name.length - 1) name.substring(0, dot) else name
}

fun normalizeArchiveName(raw: String, format: CompressFormat): String {
    val trimmed = raw.trim().trimEnd('.', ' ', '\t')
    if (trimmed.isEmpty()) return "archive." + format.extension
    val lower = trimmed.lowercase()
    var base = trimmed
    var strippedKnown = false
    for (s in KNOWN_ARCHIVE_SUFFIXES) {
        if (lower.endsWith(s) && trimmed.length > s.length) {
            base = trimmed.substring(0, trimmed.length - s.length)
            strippedKnown = true
            break
        }
    }
    if (!strippedKnown) {
        val dot = base.lastIndexOf('.')
        if (dot > 0 && dot < base.length - 1) {
            val tail = base.substring(dot + 1)
            if (tail.length in 1..5 && tail.all { it.isLetterOrDigit() }) {
                base = base.substring(0, dot)
            }
        }
    }
    base = base.trim().trimEnd('.', ' ', '\t')
    if (base.isEmpty()) base = "archive"
    return base + "." + format.extension
}

data class PreviewEntry(
    val name: String,
    val size: Long,
    val isDir: Boolean,
    val encrypted: Boolean,
    val modified: Long = 0,
    val mode: Int = 0
)

data class PreviewListing(
    val entries: List<PreviewEntry>,
    val encrypted: Boolean
)

data class ArchiveContentMatch(
    val name: String,
    val line: Int,
    val snippet: String
)

data class TestFailure(
    val name: String,
    val reason: String
)

data class FileProperties(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val sizeBytes: Long?,
    val modified: Long,
    val mime: String,
    val modeSymbolic: String?,
    val modeOctal: Int?,
    val canModify: Boolean,
    val elevated: Boolean,
    val canEditPermissions: Boolean = canModify,
    val permissionsManagedByAndroid: Boolean = false,
    val sizePartial: Boolean = false,
)

data class TestReport(
    val entries: Int,
    val totalSize: Long,
    val failures: List<TestFailure>,
    val passwordRequired: Boolean
) {
    val ok: Boolean get() = failures.isEmpty() && !passwordRequired
}
