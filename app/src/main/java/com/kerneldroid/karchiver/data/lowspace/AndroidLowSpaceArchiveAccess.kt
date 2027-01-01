package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.bestEffort
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.kerneldroid.karchiver.data.space.SpaceStamp
import java.io.EOFException
import java.io.File
import java.io.IOException

/**
 * Uses a local or already authorized archive descriptor. The callback must obtain current
 * name evidence from the same actor, without substituting another file or privilege path.
 */
internal class AndroidLowSpaceArchiveAccess private constructor(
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
        pinnedStat()
    }

    override val length: Long get() = pinnedStat().st_size

    override fun sourceModifiedMillis(): Long? =
        runCatching { MoltFileTimes.sourceStatMillis(pinnedStat()) }.getOrNull()

    internal fun spaceCheckStamp(): SpaceStamp? =
        pinnedStat().moltSpaceCheckStamp()

    override fun verifyNamedSource(): Boolean = try {
        pinnedStat()
        verifyNamed()
    } catch (_: Exception) {
        false
    }

    override fun denseAllocationUnit(): Long? {
        // Explicit mixed-volume admission is direct-only. Never use this
        // optional estimate to infer access rights for a provider/broker.
        if (identity != "$device:$inode" || !verifyNamedSource()) return null
        val size = length
        val unit = LowSpaceRustBridge.denseAllocationFd(descriptor.fd, device, inode, size)
        return unit.takeIf { verifyNamedSource() && length == size }
    }

    override fun tryExclusiveLock(): LowSpaceAdvisoryLock {
        if (!writable) return LowSpaceAdvisoryLock.UNAVAILABLE
        pinnedStat()
        return LowSpaceRustBridge.tryExclusiveLockFd(descriptor.fd)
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

    companion object {
        /**
         * Android exposed fcntlInt only at API 30. For this route we open the
         * existing file ourselves and know its mode without invoking fcntl.
         * This factory never accepts a caller-supplied descriptor.
         */
        fun openDirect(
            archive: File,
            expected: DirectSourceIdentity,
            writable: Boolean,
        ): AndroidLowSpaceArchiveAccess {
            val cloexec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) OsConstants.O_CLOEXEC else 0
            val flags = (if (writable) OsConstants.O_RDWR else OsConstants.O_RDONLY) or
                OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or cloexec
            val fd = retryInterrupted { Os.open(archive.absolutePath, flags, 0) }
            val descriptor = try {
                ParcelFileDescriptor.dup(fd)
            } finally {
                Os.close(fd)
            }
            try {
                if (retryInterrupted { Os.fstat(descriptor.fileDescriptor) }.directIdentity() != expected) {
                    refuseSource()
                }
                val access = AndroidLowSpaceArchiveAccess(
                    archive, descriptor, null, expected.device, expected.inode, writable
                ) {
                    directNamedIdentity(archive) == expected
                }
                if (!access.verifyNamedSource()) refuseSource()
                return access
            } catch (e: Throwable) {
                bestEffort { descriptor.close() }
                throw e
            }
        }

        /** Externally opened descriptors must still prove their actual mode. */
        fun fromBroker(
            archive: File,
            descriptor: ParcelFileDescriptor,
            actorId: String,
            device: Long,
            inode: Long,
            writable: Boolean,
            verifyNamed: () -> Boolean,
        ): AndroidLowSpaceArchiveAccess {
            if (!moltDescriptorModeAllows(moltDescriptorStatusFlags(descriptor), writable)) {
                throw IOException("The archive descriptor mode does not permit the selected operation")
            }
            return AndroidLowSpaceArchiveAccess(archive, descriptor, actorId, device, inode, writable, verifyNamed)
        }
    }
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
