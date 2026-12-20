package com.kerneldroid.karchiver.data.lowspace

import java.io.File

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
    fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int)
    fun truncate(newLength: Long)
    fun sync()
}
