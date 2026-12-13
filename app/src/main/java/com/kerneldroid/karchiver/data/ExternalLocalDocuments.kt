package com.kerneldroid.karchiver.data

import android.system.StructStat
import java.io.IOException
import java.lang.ref.WeakReference
import java.security.MessageDigest

internal data class LocalFileIdentity(
    val device: Long,
    val inode: Long,
    val size: Long,
    val modifiedSeconds: Long
) {
    fun sameFileAs(other: LocalFileIdentity): Boolean =
        device == other.device && inode == other.inode
}

internal enum class ExternalEditRoute { LOCAL_FILE, MEDIA_STORE }

internal data class ExternalEditBinding(
    val route: ExternalEditRoute,
    val path: String,
    val identity: LocalFileIdentity,
    val contentSha256: String,
    val mediaId: Long = -1L
)

internal data class MediaStoreRow(
    val id: Long,
    val volumeName: String?,
    val relativePath: String?,
    val displayName: String?,
    val dataPath: String?,
    val isPending: Boolean,
    val isTrashed: Boolean,
    val mediaType: Int
)

internal interface PositionalFile {
    fun write(bytes: ByteArray, offset: Int, count: Int, position: Long): Int
    fun truncate(length: Long)
    fun sync()
}

internal class SessionBindings<K : Any, V : Any> {
    private class Entry<K : Any, V : Any>(val key: WeakReference<K>, var value: V)

    private val entries = ArrayList<Entry<K, V>>()

    @Synchronized
    fun get(key: K): V? {
        purge()
        return entries.firstOrNull { it.key.get() === key }?.value
    }

    @Synchronized
    fun put(key: K, value: V) {
        purge()
        val existing = entries.firstOrNull { it.key.get() === key }
        if (existing != null) existing.value = value else entries += Entry(WeakReference(key), value)
    }

    @Synchronized
    fun size(): Int {
        purge()
        return entries.size
    }

    private fun purge() {
        entries.removeAll { it.key.get() == null }
    }
}

internal object ExternalLocalDocuments {

    const val MEDIA_STORE_AUTHORITY = "media"
    const val MEDIA_TYPE_NONE = 0
    const val MEDIA_TYPE_DOCUMENT = 6

    private val mediaStoreFileVolumes = setOf("external", "external_primary")

    fun identityOf(stat: StructStat): LocalFileIdentity =
        LocalFileIdentity(
            device = stat.st_dev,
            inode = stat.st_ino,
            size = stat.st_size,
            modifiedSeconds = stat.st_mtime
        )

    fun sharedStoragePath(descriptorPath: String, primaryRoot: String): String? {
        val root = primaryRoot.trimEnd('/')
        if (root.isEmpty() || !root.startsWith("/")) return null
        if (descriptorPath.indexOf('\u0000') >= 0 || descriptorPath.endsWith(" (deleted)")) return null
        if (!descriptorPath.startsWith("$root/")) return null
        val segments = descriptorPath.removePrefix("$root/").split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        if (segments.first().equals("Android", ignoreCase = true)) return null
        return descriptorPath
    }

    /**
     * MediaProvider may open a shared-storage file through its per-user FUSE view, so a descriptor
     * for `/storage/emulated/<user>/x` can read back as `/mnt/user/<user>/emulated/<user>/x`
     * (seen on One UI 9 / Android 17). Map that view back to the primary root for the calling
     * user only. The result is a candidate: the caller must still check that it names the
     * descriptor's device and inode.
     */
    fun mediaProviderDescriptorPath(descriptorPath: String, primaryRoot: String, userId: Int): String? {
        sharedStoragePath(descriptorPath, primaryRoot)?.let { return it }
        val root = primaryRoot.trimEnd('/')
        if (userId < 0 || root != "/storage/emulated/$userId") return null
        val userView = "/mnt/user/$userId/emulated/$userId/"
        if (!descriptorPath.startsWith(userView)) return null
        return sharedStoragePath(root + "/" + descriptorPath.removePrefix(userView), primaryRoot)
    }

    fun mediaStoreFileItemId(
        authority: String?,
        pathSegments: List<String>,
        query: String?,
        fragment: String?
    ): Long? {
        if (authority != MEDIA_STORE_AUTHORITY || query != null || fragment != null) return null
        if (pathSegments.size != 3) return null
        val (volume, collection, id) = pathSegments
        if (volume !in mediaStoreFileVolumes || collection != "file") return null
        if (id.isEmpty() || id.length > 18 || !id.all { it in '0'..'9' }) return null
        return id.toLong().takeIf { it > 0L }
    }

    fun mediaStoreDocumentPath(row: MediaStoreRow, itemId: Long, primaryRoot: String): String? {
        if (row.id != itemId || row.isPending || row.isTrashed) return null
        if (row.volumeName != "external_primary") return null
        if (row.mediaType != MEDIA_TYPE_NONE && row.mediaType != MEDIA_TYPE_DOCUMENT) return null
        val name = row.displayName ?: return null
        if (name.isEmpty() || name == "." || name == ".." || name.contains('/')) return null
        val relative = row.relativePath?.let { if (it == "/") "" else it } ?: return null
        if (relative.isNotEmpty() && !relative.endsWith("/")) return null
        val expected = primaryRoot.trimEnd('/') + "/" + relative + name
        if (row.dataPath != expected) return null
        return sharedStoragePath(expected, primaryRoot)
    }

    fun overwriteInPlace(file: PositionalFile, original: ByteArray, replacement: ByteArray) {
        try {
            writeFully(file, replacement)
            file.truncate(replacement.size.toLong())
            file.sync()
        } catch (writeFailure: Exception) {
            val restored = runCatching {
                writeFully(file, original)
                file.truncate(original.size.toLong())
                file.sync()
            }.isSuccess
            if (restored) {
                throw IOException("Saving failed and the original content was restored", writeFailure)
            }
            throw IOException("Saving failed and the original content could not be restored", writeFailure)
        }
    }

    private fun writeFully(file: PositionalFile, bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val written = file.write(bytes, offset, bytes.size - offset, offset.toLong())
            if (written <= 0) throw IOException("No progress while writing")
            offset += written
        }
    }

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
