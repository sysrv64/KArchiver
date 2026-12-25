package com.kerneldroid.karchiver.data.lowspace

import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.EOFException
import java.io.File
import java.io.IOException

/**
 * Uses a local or already authorized archive descriptor. The callback must obtain current
 * name evidence from the same actor, without substituting another file or privilege path.
 */
class AndroidLowSpaceArchiveAccess(
    override val archive: File,
    private val descriptor: ParcelFileDescriptor,
    actorId: String?,
    override val device: Long,
    override val inode: Long,
    override val writable: Boolean,
    private val verifyNamed: () -> Boolean
) : LowSpaceArchiveAccess {
    override val identity: String = actorId?.let { "$it:$device:$inode" } ?: "$device:$inode"

    init {
        require(archive.isAbsolute && (actorId == null || actorId.isNotBlank()))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            throw IOException(
                if (actorId != null) "Privileged in-place extraction requires Android 11 or later"
                else "In-place extraction requires Android 11 or later"
            )
        }
        val flags = retryInterrupted { Os.fcntlInt(descriptor.fileDescriptor, OsConstants.F_GETFL, 0) }
        val mode = flags and OsConstants.O_ACCMODE
        if (mode == OsConstants.O_WRONLY ||
            (writable && (mode != OsConstants.O_RDWR || (flags and OsConstants.O_APPEND) != 0))
        ) {
            throw IOException("The archive descriptor mode does not permit the selected operation")
        }
        pinnedStat()
    }

    override val length: Long get() = pinnedStat().st_size

    override fun verifyNamedSource(): Boolean = try {
        pinnedStat()
        verifyNamed()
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
            if (got <= 0) throw EOFException("Archive descriptor ended during a positioned read")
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
            if (sent <= 0) throw IOException("Archive descriptor made no progress during a positioned write")
            done += sent
        }
    }

    override fun truncate(newLength: Long) {
        check(writable)
        require(newLength >= 0)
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
        if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1L ||
            stat.st_dev != device || stat.st_ino != inode || stat.st_size < 0L
        ) {
            throw IOException("Archive descriptor no longer identifies its authorized regular file")
        }
        return stat
    }

    private fun checkRange(offset: Long, capacity: Int, bufferOffset: Int, count: Int) {
        require(offset >= 0 && count >= 0 && offset <= Long.MAX_VALUE - count &&
            bufferOffset >= 0 && bufferOffset <= capacity - count)
    }

    private inline fun <T> retryInterrupted(block: () -> T): T {
        while (true) {
            try {
                return block()
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.EINTR) throw IOException("Archive descriptor I/O failed", e)
            }
        }
    }
}
