package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import java.io.File

/** Production facade for narrow native filesystem operations. The Android
 * Molt transaction and recovery continue to use the established Kotlin WAL. */
object LowSpaceRustBridge {

    fun isAvailable(): Boolean = RustBridge.isLoaded()

    /**
     * Releases aligned allocated blocks in `[start, end)` on an open seekable RW descriptor via
     * `fallocate(FALLOC_FL_PUNCH_HOLE | FALLOC_FL_KEEP_SIZE)`. Returns punched bytes (>= 0), or -1.
     */
    fun punchHoleFd(fd: Int, start: Long, end: Long, blockSize: Long = 4096L): Long {
        if (!RustBridge.isLoaded() || fd < 0 || start < 0L || end <= start) return -1L
        return runCatching { RustBridge.lowspacePunchHoleFd(fd, start, end, blockSize) }.getOrDefault(-1L)
    }

    private fun validDenseUnit(unit: Long): Long? =
        unit.takeIf { it in 4096L..1024L * 1024L && it and (it - 1L) == 0L }

    fun denseAllocationFd(fd: Int, dev: Long, ino: Long, length: Long): Long? {
        if (!RustBridge.isLoaded() || fd < 0 || length <= 0L) return null
        return runCatching { validDenseUnit(RustBridge.lowspaceDenseAllocationFd(fd, dev, ino, length)) }.getOrNull()
    }

    fun denseAllocationPath(path: File, dev: Long, ino: Long, length: Long): Long? {
        if (!RustBridge.isLoaded() || length <= 0L) return null
        return runCatching {
            validDenseUnit(RustBridge.lowspaceDenseAllocationPath(path.path, dev, ino, length))
        }.getOrNull()
    }

    fun tryExclusiveLockFd(fd: Int): LowSpaceAdvisoryLock {
        if (!RustBridge.isLoaded() || fd < 0) return LowSpaceAdvisoryLock.UNAVAILABLE
        return when (runCatching { RustBridge.lowspaceTryLockFd(fd) }.getOrDefault(2)) {
            0 -> LowSpaceAdvisoryLock.ACQUIRED
            1 -> LowSpaceAdvisoryLock.BUSY
            else -> LowSpaceAdvisoryLock.UNAVAILABLE
        }
    }

    /** Read F_GETFL on an already-owned FD. Never creates, opens or writes a source. */
    fun descriptorStatusFlagsFd(fd: Int): Int? {
        if (!RustBridge.isLoaded() || fd < 0) return null
        return runCatching { RustBridge.lowspaceDescriptorStatusFlags(fd).takeIf { it >= 0 } }.getOrNull()
    }

}
