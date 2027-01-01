package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.bestEffort
import android.content.ContentResolver
import android.net.Uri
import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.data.storage.SafGrants
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.kerneldroid.karchiver.data.space.SpaceStamp
import java.io.EOFException
import java.io.File
import java.io.IOException

/**
 * [LowSpaceArchiveAccess] backed by a seekable read/write SAF `content://` descriptor.
 * Keeps the caller-selected [ParcelFileDescriptor] pinned for the entire session, rejects
 * append-only/non-regular handles, verifies `device:inode` identity on every access, and
 * supports aligned `fallocate(FALLOC_FL_PUNCH_HOLE | FALLOC_FL_KEEP_SIZE)` via the native bridge.
 */
class SafLowSpaceArchiveAccess private constructor(
    override val archive: File,
    val uri: Uri,
    private val resolver: ContentResolver,
    private val persistedGrant: Uri,
    private val descriptor: ParcelFileDescriptor,
    override val device: Long,
    override val inode: Long,
    override val writable: Boolean,
) : LowSpaceArchiveAccess {

    override val identity: String = "saf:${uri.authority}:$device:$inode"

    override val length: Long get() = pinnedStat().st_size

    override fun sourceModifiedMillis(): Long? =
        runCatching { MoltFileTimes.sourceStatMillis(pinnedStat()) }.getOrNull()

    internal fun spaceCheckStamp(): SpaceStamp? =
        pinnedStat().moltSpaceCheckStamp()

    override fun verifyNamedSource(): Boolean = try {
        // A still-open RW FD and a successful read reopen do not prove the write grant
        // survived. The engine calls this again before destructive transaction boundaries.
        if (!resolver.hasMoltGrant(persistedGrant, writable)) return false
        val pinned = pinnedStat()
        val reopened = resolver.openFileDescriptor(uri, "r") ?: return false
        reopened.use { pfd ->
            val current = retryInterrupted { Os.fstat(pfd.fileDescriptor) }
            OsConstants.S_ISREG(current.st_mode) &&
                current.st_nlink == 1L && current.st_dev == pinned.st_dev &&
                current.st_ino == pinned.st_ino &&
                current.st_size == pinned.st_size
        }
    } catch (_: Exception) {
        false
    }

    override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
        checkRange(offset, buffer.size, dstOffset, count)
        var done = 0
        while (done < count) {
            val got = retryInterrupted {
                Os.pread(descriptor.fileDescriptor, buffer, dstOffset + done, count - done, offset + done)
            }
            if (got <= 0) throw EOFException("SAF descriptor ended during a positioned read")
            done += got
        }
    }

    override fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int) {
        check(writable)
        checkRange(offset, buffer.size, srcOffset, count)
        var done = 0
        while (done < count) {
            val sent = retryInterrupted {
                Os.pwrite(descriptor.fileDescriptor, buffer, srcOffset + done, count - done, offset + done)
            }
            if (sent <= 0) throw IOException("SAF descriptor made no progress during a positioned write")
            done += sent
        }
    }

    override fun truncate(newLength: Long) {
        check(writable)
        require(newLength >= 0L)
        retryInterrupted { Os.ftruncate(descriptor.fileDescriptor, newLength) }
    }

    override fun sync() {
        retryInterrupted { Os.fsync(descriptor.fileDescriptor) }
    }

    override fun tryExclusiveLock(): LowSpaceAdvisoryLock =
        if (!writable) LowSpaceAdvisoryLock.UNAVAILABLE else LowSpaceRustBridge.tryExclusiveLockFd(descriptor.fd)

    override fun punchHole(start: Long, end: Long, blockSize: Long): Long {
        if (!writable) return -1L
        return LowSpaceRustBridge.punchHoleFd(descriptor.fd, start, end, blockSize)
    }

    override fun close() = descriptor.close()

    private fun pinnedStat(): android.system.StructStat {
        val stat = retryInterrupted { Os.fstat(descriptor.fileDescriptor) }
        if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1L || stat.st_dev != device || stat.st_ino != inode || stat.st_size < 0L) {
            throw IOException("SAF descriptor no longer matches the selected regular archive")
        }
        return stat
    }

    private fun checkRange(offset: Long, capacity: Int, bufferOffset: Int, count: Int) {
        require(
            offset >= 0L && count >= 0 && offset <= Long.MAX_VALUE - count &&
                bufferOffset >= 0 && bufferOffset <= capacity - count
        )
    }

    private inline fun <T> retryInterrupted(block: () -> T): T {
        while (true) {
            try {
                return block()
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.EINTR) throw IOException("SAF descriptor I/O failed", e)
            }
        }
    }

    companion object {
        // Only the Android external storage provider has the volume:path mapping used here.
        internal suspend fun resolveDocument(grants: SafGrants, archive: File, volumes: List<AppVolume>): Uri? {
            val binding = grants.bindingForFile(archive, volumes, forWrite = true) ?: return null
            val tree = binding.treeUri
            if (tree.authority != SafGrants.EXTERNAL_STORAGE_AUTHORITY || !DocumentsContract.isTreeUri(tree)) return null
            val volume = binding.volume
            return try {
                val root = volume.root.canonicalFile
                if (archive.canonicalFile != archive || !archive.toPath().startsWith(root.toPath())) return null
                val relative = root.toPath().relativize(archive.toPath()).toString()
                val volumeId = if (volume.isPrimary) "primary" else volume.id.removePrefix("vol-")
                val id = archiveDocumentId(DocumentsContract.getTreeDocumentId(tree), volumeId, relative) ?: return null
                DocumentsContract.buildDocumentUriUsingTree(tree, id)
            } catch (_: Exception) {
                null
            }
        }

        /**
         * Opens a `content://` document URI backed by a seekable regular file.
         * Returns `null` if the provider does not expose a regular seekable RW descriptor.
         */
        fun open(
            resolver: ContentResolver,
            uri: Uri,
            syntheticArchivePath: File,
            writable: Boolean,
        ): SafLowSpaceArchiveAccess? {
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.P) return null
            if (uri.scheme != "content") return null
            val grant = try {
                if (DocumentsContract.isTreeUri(uri)) {
                    if (uri.authority != SafGrants.EXTERNAL_STORAGE_AUTHORITY) return null
                    val tree = DocumentsContract.getTreeDocumentId(uri)
                    val document = DocumentsContract.getDocumentId(uri)
                    val (volume, path) = SafGrants.splitTreeDocId(document) ?: return null
                    if (archiveDocumentId(tree, volume, path) != document) return null
                    DocumentsContract.buildTreeDocumentUri(SafGrants.EXTERNAL_STORAGE_AUTHORITY, tree)
                } else uri
            } catch (_: Exception) {
                return null
            }
            val pfd = try {
                if (!resolver.hasMoltGrant(grant, writable)) return null
                resolver.openFileDescriptor(uri, if (writable) "rw" else "r") ?: return null
            } catch (_: Exception) {
                return null
            }
            return try {
                if (!moltDescriptorModeAllows(moltDescriptorStatusFlags(pfd), writable)) {
                    pfd.close()
                    return null
                }
                val stat = Os.fstat(pfd.fileDescriptor)
                if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1L || stat.st_size < 0L) {
                    pfd.close()
                    return null
                }
                // Confirm seekability before admitting.
                Os.lseek(pfd.fileDescriptor, 0L, OsConstants.SEEK_CUR)
                SafLowSpaceArchiveAccess(
                    archive = syntheticArchivePath,
                    uri = uri,
                    resolver = resolver,
                    persistedGrant = grant,
                    descriptor = pfd,
                    device = stat.st_dev,
                    inode = stat.st_ino,
                    writable = writable,
                )
            } catch (_: Exception) {
                bestEffort { pfd.close() }
                null
            }
        }
    }
}

internal fun archiveDocumentId(tree: String, volume: String, relative: String): String? {
    val (root, base) = SafGrants.splitTreeDocId(tree) ?: return null
    if (!root.equals(volume, ignoreCase = true) || tree != "$root:$base") return null
    if (relative.split('/').any { it.isEmpty() || it == "." || it == ".." || '\u0000' in it }) return null
    if (base.isNotEmpty() && !relative.startsWith("$base/")) return null
    return "$root:$relative"
}

private fun ContentResolver.hasMoltGrant(grant: Uri, writable: Boolean): Boolean =
    persistedUriPermissions.any { perm ->
        perm.uri == grant && perm.isReadPermission && (!writable || perm.isWritePermission)
    }
