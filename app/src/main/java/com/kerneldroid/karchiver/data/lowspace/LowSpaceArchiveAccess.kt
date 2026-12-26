package com.kerneldroid.karchiver.data.lowspace

import android.os.Build
import android.system.StructStat
import com.kerneldroid.karchiver.data.space.SpaceStamp
import java.io.File

enum class LowSpaceAdvisoryLock { ACQUIRED, BUSY, UNAVAILABLE }

/**
 * A capability for one already authorized, regular archive. The owner keeps it open for the whole
 * operation and closes it afterward. The engine never reopens its path under the app UID.
 * [verifyNamedSource] must check the recorded name under the same actor against the pinned inode.
 */
interface LowSpaceArchiveAccess : RandomAccessSource {
    val archive: File
    val identity: String
    val device: Long
    val inode: Long
    val writable: Boolean get() = true

    fun verifyNamedSource(): Boolean
    /** Best-effort source filesystem timestamp, before any destructive cut. */
    fun sourceModifiedMillis(): Long? = null
    /** Allocation unit only when the entire exact source descriptor has a
     * proven dense, aligned, unshared extent map. Null grants no extra
     * forecast credit; this never authorizes a destructive cut. */
    fun denseAllocationUnit(): Long? = null
    /** Nonblocking cooperative exclusive lock, held until this pinned source is closed.
     * This is not protection against writers that ignore advisory locking. */
    fun tryExclusiveLock(): LowSpaceAdvisoryLock = LowSpaceAdvisoryLock.UNAVAILABLE
    fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int)
    fun truncate(newLength: Long)
    fun sync()
    /**
     * Releases aligned allocated blocks in `[start, end)` without changing logical file size.
     * Returns punched byte count (>= 0), or `-1` when hole punching is unavailable or refused.
     */
    fun punchHole(start: Long, end: Long, blockSize: Long = 4096L): Long = -1L
}

/** Snapshot a live read-only descriptor without storing it in the UI estimate. */
internal fun StructStat.moltSpaceCheckStamp(): SpaceStamp? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) return null
    return SpaceStamp(st_dev, st_ino, st_size, st_mtim.tv_sec, st_mtim.tv_nsec,
        st_ctim.tv_sec, st_ctim.tv_nsec, false)
}
