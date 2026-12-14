package com.kerneldroid.karchiver.data

import android.system.StructStat
import java.io.File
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

/** How a provider's read-granted documents may be edited in place. */
internal enum class ExternalProviderRole {
    /** The platform MediaStore provider: only its file items, written through the provider. */
    MEDIA_STORE,

    /** A supported provider whose documents are checked against their shared-storage path. */
    VERIFIED_PATH,

    /** Anything else stays read-only. */
    UNSUPPORTED
}

/** The provider that served a document, kept to check that the same provider still serves it at save. */
internal data class ExternalProviderIdentity(
    val authority: String,
    val packageName: String,
    val uid: Int
)

internal data class ExternalEditBinding(
    val route: ExternalEditRoute,
    val path: String,
    val identity: LocalFileIdentity,
    val contentSha256: String,
    val mediaId: Long = -1L,
    val provider: ExternalProviderIdentity? = null,
    val parentIdentity: LocalFileIdentity? = null,
    /** A save may have changed the file without being verified; the document has to be reopened. */
    val needsReopen: Boolean = false
)

/** Why a save of a read-granted document did not complete, from the editor's point of view. */
internal class ExternalSaveException(val outcome: Outcome, cause: Throwable? = null) :
    IOException(outcome.name, cause) {
    enum class Outcome {
        /** The document changed, moved or disappeared; the edit was refused before its bytes were written. */
        CHANGED,

        /** Access to the document or to shared storage was lost; the edit was refused before its bytes were written. */
        NO_ACCESS,

        /** The text exceeds what the editor can reopen; the edit was refused before its bytes were written. */
        TOO_LARGE,

        /** Writing failed after it started; the previous contents were written back. */
        ROLLED_BACK,

        /** The document may have changed and the result is unknown; it has to be reopened. */
        UNVERIFIED,

        /** An earlier save left the document unverified; it has to be reopened first. */
        REOPEN_REQUIRED
    }

    val invalidatesSession: Boolean
        get() = outcome == Outcome.ROLLED_BACK || outcome == Outcome.UNVERIFIED
}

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

/**
 * Points inside a save of a read-granted document where instrumentation tests interleave other
 * actions or inject failures. Production uses [NONE].
 */
internal interface ExternalEditHooks {
    /** Right before a MediaStore document is opened for writing. */
    fun beforeProviderWriteOpen() {}

    /** After new bytes were written through a provider descriptor, before it is closed and verified. */
    fun afterProviderWrite() {}

    /** After the replacement of a path document was staged, before the final checks and the rename. */
    fun beforeLocalCommitChecks(staged: File) {}

    companion object {
        val NONE = object : ExternalEditHooks {}
    }
}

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

    /**
     * Indexed MediaStore items are edited from a read grant only from Android 12 on; earlier they stay
     * read-only and never fall back to the path route.
     */
    const val MIN_MEDIA_STORE_EDIT_SDK = 31

    /**
     * Providers whose read-granted documents may be edited through their verified shared-storage
     * path: Samsung My Files hands out such URIs for files it has not indexed in MediaStore
     * (measured on One UI 4–9). Each entry is (package, authority, first path segment).
     */
    private val verifiedPathProviders = setOf(
        Triple("com.sec.android.app.myfiles", "com.sec.android.app.myfiles.FileProvider", "device_storage")
    )

    /**
     * Classifies the provider behind [authority] before the URI's item is parsed, so a MediaStore
     * URI that fails the MediaStore checks can never be edited through another route.
     */
    fun providerRole(
        authority: String?,
        pathSegments: List<String>,
        providerAuthorities: String?,
        providerPackage: String?,
        providerIsSystem: Boolean,
        userId: Int,
        sdkInt: Int
    ): ExternalProviderRole {
        if (authority == null) return ExternalProviderRole.UNSUPPORTED
        val authorityHost = authority.substringAfterLast('@')
        val served = providerAuthorities?.split(';').orEmpty()
        if (authorityHost == MEDIA_STORE_AUTHORITY || MEDIA_STORE_AUTHORITY in served) {
            return if (providerIsSystem && authority == MEDIA_STORE_AUTHORITY && sdkInt >= MIN_MEDIA_STORE_EDIT_SDK) {
                ExternalProviderRole.MEDIA_STORE
            } else {
                ExternalProviderRole.UNSUPPORTED
            }
        }
        if (!providerIsSystem || providerPackage == null || '@' in authority) return ExternalProviderRole.UNSUPPORTED
        val supported = verifiedPathProviders.any { (pkg, auth, root) ->
            pkg == providerPackage && auth == authority && authority in served &&
                pathSegments.size >= 3 && pathSegments[0] == root && pathSegments[1] == userId.toString()
        }
        return if (supported) ExternalProviderRole.VERIFIED_PATH else ExternalProviderRole.UNSUPPORTED
    }

    /**
     * Reads exactly [expectedSize] bytes through [read] (which fills a buffer from a position and
     * returns the count, or ≤ 0 at the end). Returns null without allocating more than
     * [expectedSize] bytes if the size exceeds [maxBytes], or the data turns out shorter or longer.
     */
    fun readExactly(expectedSize: Long, maxBytes: Long, read: (ByteArray, Int, Int, Long) -> Int): ByteArray? {
        if (expectedSize < 0 || expectedSize > maxBytes || expectedSize > Int.MAX_VALUE - 1) return null
        val out = ByteArray(expectedSize.toInt())
        var position = 0
        while (position < out.size) {
            val n = read(out, position, out.size - position, position.toLong())
            if (n <= 0) {
                out.fill(0)
                return null
            }
            position += n
        }
        val probe = ByteArray(1)
        if (read(probe, 0, 1, expectedSize) > 0) {
            out.fill(0)
            return null
        }
        return out
    }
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

    /**
     * The shared-storage path of a MediaProvider descriptor whose link reads [descriptorPath], as
     * used by both the load and every save check. A link through the per-user FUSE view is
     * accepted only if [regularFileAt] (an lstat that does not follow symlinks) shows that the
     * mapped path is the [descriptor]'s file: same device and inode.
     */
    fun verifiedMediaProviderPath(
        descriptorPath: String,
        primaryRoot: String,
        userId: Int,
        descriptor: LocalFileIdentity,
        regularFileAt: (String) -> LocalFileIdentity?
    ): String? {
        val path = mediaProviderDescriptorPath(descriptorPath, primaryRoot, userId) ?: return null
        if (path == descriptorPath) return path
        return path.takeIf { regularFileAt(it)?.sameFileAs(descriptor) == true }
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
                throw ExternalSaveException(ExternalSaveException.Outcome.ROLLED_BACK, writeFailure)
            }
            throw ExternalSaveException(ExternalSaveException.Outcome.UNVERIFIED, writeFailure)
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
