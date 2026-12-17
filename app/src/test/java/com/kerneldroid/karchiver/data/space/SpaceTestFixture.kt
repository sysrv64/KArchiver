package com.kerneldroid.karchiver.data.space

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject

internal fun File.ordinaryZip(
    vararg items: Pair<String, String>,
    store: Boolean = false,
    archiveComment: String? = null
): File = apply {
    ZipOutputStream(outputStream()).use { out ->
        if (archiveComment != null) out.setComment(archiveComment)
        for ((path, text) in items) {
            val bytes = text.toByteArray()
            val e = ZipEntry(path)
            if (store) {
                e.method = ZipEntry.STORED
                e.size = bytes.size.toLong()
                e.compressedSize = e.size
                e.crc = CRC32().apply { update(bytes) }.value
            }
            out.putNextEntry(e)
            out.write(bytes)
            out.closeEntry()
        }
    }
}

internal fun ordinaryDirectoryJson(archive: File): String = ZipFile(archive).use { zip ->
    val entries = JSONArray()
    // Native listing order need not be central-directory order.
    for (entry in zip.entries().toList().reversed()) {
        entries.put(JSONObject().put("name", entry.name).put("size", entry.size)
            .put("isDir", entry.isDirectory).put("encrypted", false))
    }
    JSONObject().put("encrypted", false).put("entries", entries).toString()
}

internal class TestSpaceProbe : SpaceProbe {
    var onRead: (File) -> String = ::ordinaryDirectoryJson
    var onBudget: () -> SpaceBudget = { SpaceBudget(128L * 1_048_576L, 4096L) }
    var onVolume: (File) -> Long = { 12L }
    var onMounted: (File) -> Boolean = { true }
    var readCalls = 0
    override fun mounted(root: File): Boolean = onMounted(root)
    override fun budget(path: File): SpaceBudget = onBudget()
    override fun nativeListing(archive: File): String {
        readCalls++
        return onRead(archive)
    }

    override fun stamp(path: File): SpaceStamp? {
        val attrs = try {
            Files.readAttributes(path.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return null
        }
        require(!attrs.isSymbolicLink && (attrs.isDirectory || attrs.isRegularFile))
        val modified = attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS)
        val created = attrs.creationTime().to(TimeUnit.NANOSECONDS)
        return SpaceStamp(onVolume(path), attrs.fileKey().hashCode().toLong(), attrs.size(),
            modified / 1_000_000_000L, modified % 1_000_000_000L,
            created / 1_000_000_000L, created % 1_000_000_000L, attrs.isDirectory)
    }
}
