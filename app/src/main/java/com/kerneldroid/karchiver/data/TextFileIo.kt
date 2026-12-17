package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.data.elevation.isAndroidDataOrObbPath
import com.kerneldroid.karchiver.data.elevation.isAndroidSystemPath
import com.kerneldroid.karchiver.text.api.DirectoryEntry
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

internal const val MAX_TEXT_BYTES = 2L * 1024L * 1024L

internal fun checkTextSize(size: Long) {
    if (size > MAX_TEXT_BYTES) error("File exceeds ${MAX_TEXT_BYTES / (1024L * 1024L)} MiB limit")
}

internal fun readBoundedText(input: InputStream, declaredSize: Long? = null): ByteArray {
    val expected = declaredSize?.takeIf { it >= 0 }
    if (expected != null) checkTextSize(expected)
    val out = ByteArrayOutputStream(expected?.toInt() ?: 16 * 1024)
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val n = input.read(buffer)
        if (n == -1) break
        if (n <= 0) throw IOException("Input stream made no progress")
        val total = out.size().toLong() + n
        checkTextSize(total)
        if (expected != null && total > expected) throw TransferLengthException(expected, total)
        out.write(buffer, 0, n)
    }
    if (expected != null && out.size().toLong() != expected) {
        throw TransferLengthException(expected, out.size().toLong())
    }
    return out.toByteArray()
}

internal fun commitTextFile(target: File, overwrite: Boolean, write: (File) -> Unit) {
    val parent = target.absoluteFile.parentFile ?: error("Missing parent directory")
    if (!parent.isDirectory) throw IOException("Directory unavailable")
    val before = if (existsLocalNoFollow(target)) {
        if (!overwrite) throw FileAlreadyExistsException(target.path)
        Files.readAttributes(target.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            .also { if (!it.isRegularFile) throw IOException("Not a regular file") }
    } else null
    // A valid 255-byte target must still leave room for a sibling temporary.
    val tmp = File(parent, ".${UUID.randomUUID()}.kt-tmp")
    if (!tmp.createNewFile()) throw IOException("Could not stage document")
    try {
        write(tmp)
        if (before != null) checkSourceUnchanged(target.toPath(), before)
        publishSibling(tmp, target, replaceExisting = before != null)
    } finally {
        tmp.delete()
    }
}

internal suspend fun listSaveDirectory(
    dir: File,
    fallback: suspend () -> List<DirectoryEntry>?
): List<DirectoryEntry> {
    val entries = dir.listFiles()?.map { file ->
        val path = file.absolutePath
        val folder = file.isDirectory
        DirectoryEntry(
            name = file.name,
            path = path,
            isDirectory = folder,
            size = if (folder) 0L else file.length(),
            isShizukuPath = isAndroidDataOrObbPath(path),
            isRootReadOnly = isAndroidSystemPath(path)
        )
    } ?: fallback() ?: throw IOException("Directory unavailable")
    return entries.sortedWith(
        compareByDescending<DirectoryEntry> { it.isDirectory }
            .thenBy { it.name.lowercase() }
            .thenBy { it.name }
    )
}
