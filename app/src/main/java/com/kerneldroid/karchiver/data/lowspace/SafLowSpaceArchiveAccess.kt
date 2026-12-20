package com.kerneldroid.karchiver.data.lowspace

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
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
    private val descriptor: ParcelFileDescriptor,
    override val device: Long,
    override val inode: Long,
    override val writable: Boolean,
) : LowSpaceArchiveAccess {

    override val identity: String = "saf:${uri.authority}:$device:$inode"

    override val length: Long get() = pinnedStat().st_size

    override fun verifyNamedSource(): Boolean = try {
        val pinned = pinnedStat()
        val reopened = resolver.openFileDescriptor(uri, "r") ?: return false
        reopened.use { pfd ->
            val current = retryInterrupted { Os.fstat(pfd.fileDescriptor) }
            OsConstants.S_ISREG(current.st_mode) &&
                current.st_dev == pinned.st_dev &&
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

    override fun punchHole(start: Long, end: Long, blockSize: Long): Long {
        if (!writable) return -1L
        return LowSpaceRustBridge.punchHoleFd(descriptor.fd, start, end, blockSize)
    }

    override fun close() = descriptor.close()

    private fun pinnedStat(): android.system.StructStat {
        val stat = retryInterrupted { Os.fstat(descriptor.fileDescriptor) }
        if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_dev != device || stat.st_ino != inode || stat.st_size < 0L) {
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
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return null
            if (uri.scheme != "content" || DocumentsContract.isTreeUri(uri)) return null
            val hasPersisted = resolver.persistedUriPermissions.any { perm ->
                perm.uri == uri && perm.isReadPermission && (!writable || perm.isWritePermission)
            }
            if (!hasPersisted) return null
            val pfd = try {
                resolver.openFileDescriptor(uri, if (writable) "rw" else "r") ?: return null
            } catch (_: Exception) {
                return null
            }
            return try {
                val flags = Os.fcntlInt(pfd.fileDescriptor, OsConstants.F_GETFL, 0)
                val mode = flags and OsConstants.O_ACCMODE
                if (mode == OsConstants.O_WRONLY ||
                    (writable && (mode != OsConstants.O_RDWR || (flags and OsConstants.O_APPEND) != 0))
                ) {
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
                    descriptor = pfd,
                    device = stat.st_dev,
                    inode = stat.st_ino,
                    writable = writable,
                )
            } catch (_: Exception) {
                runCatching { pfd.close() }
                null
            }
        }
    }
}
