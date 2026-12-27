package com.kerneldroid.karchiver.data.elevation

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes

/** Provider responses are materialized before the browser's global walk budget can inspect
 * them. Bound their own per-directory allocation; ordinary browse cursors remain unchanged. */
internal const val MAX_MEASUREMENT_CHILDREN = 32_768

internal class MeasurementDirectorySnapshot private constructor(
    val names: Array<String>,
    private val original: BasicFileAttributes
) {
    fun current(dir: File): Boolean = try {
        val current = Files.readAttributes(dir.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        dir.canonicalFile == dir && current.isDirectory && current.fileKey() == original.fileKey() &&
            current.lastModifiedTime() == original.lastModifiedTime() && current.creationTime() == original.creationTime()
    } catch (_: Exception) { false }

    companion object {
        fun read(dir: File, maxEntries: Int = MAX_MEASUREMENT_CHILDREN): MeasurementDirectorySnapshot? {
            return try {
                val original = Files.readAttributes(dir.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (maxEntries < 0 || !original.isDirectory || dir.canonicalFile != dir) null else {
                    val names = ArrayList<String>()
                    Files.newDirectoryStream(dir.toPath()).use { stream ->
                        for (path in stream) {
                            if (names.size >= maxEntries) return null
                            names.add(path.fileName.toString())
                        }
                    }
                    MeasurementDirectorySnapshot(names.toTypedArray(), original).takeIf { it.current(dir) }
                }
            } catch (_: Exception) { null }
        }
    }
}
