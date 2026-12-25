package com.kerneldroid.karchiver.data.lowspace

import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption

/** Single-name regular-file evidence. Preserve the existing device:inode journal format. */
internal data class DirectSourceIdentity(val device: Long, val inode: Long) {
    override fun toString() = "$device:$inode"
}

private fun refuseSource(): Nothing =
    throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Archive is not the selected single-link regular file")

internal fun directNamedIdentity(archive: File): DirectSourceIdentity {
    if (archive.canonicalFile != archive) refuseSource()
    if (Build.VERSION.SDK_INT > 0) {
        return Os.lstat(archive.absolutePath).directIdentity()
    }
    // The JVM regression harness supplies Android SDK stubs, not real Os calls.
    val attributes = Files.readAttributes(
        archive.toPath(), "unix:dev,ino,nlink,isRegularFile", LinkOption.NOFOLLOW_LINKS
    )
    if (attributes["isRegularFile"] != true || (attributes["nlink"] as Number).toLong() != 1L) refuseSource()
    return DirectSourceIdentity((attributes["dev"] as Number).toLong(), (attributes["ino"] as Number).toLong())
}

private fun StructStat.directIdentity(): DirectSourceIdentity {
    if (!OsConstants.S_ISREG(st_mode) || st_nlink != 1L || st_size < 0L) refuseSource()
    return DirectSourceIdentity(st_dev, st_ino)
}

/** Direct sources are existing files only. Neither the open nor any fallback is allowed
 * to create a missing path, truncate an existing one, follow a leaf symlink, or block on a FIFO. */
internal fun openDirectLowSpaceArchive(archive: File, writable: Boolean, expectedIdentity: String? = null): LowSpaceArchiveAccess {
    val expected = directNamedIdentity(archive)
    if (expectedIdentity != null && expectedIdentity != expected.toString()) refuseSource()
    if (Build.VERSION.SDK_INT == 0) return HostDirectSource(archive, expected, writable)
    val fd = openDirectFd(archive, writable)
    val descriptor = try {
        ParcelFileDescriptor.dup(fd)
    } finally {
        Os.close(fd)
    }
    try {
        if (Os.fstat(descriptor.fileDescriptor).directIdentity() != expected) refuseSource()
        val access = AndroidLowSpaceArchiveAccess(
            archive, descriptor, null, expected.device, expected.inode, writable
        ) {
            directNamedIdentity(archive) == expected
        }
        if (!access.verifyNamedSource()) refuseSource()
        return access
    } catch (e: Throwable) {
        runCatching { descriptor.close() }
        throw e
    }
}

private fun openDirectFd(file: File, writable: Boolean): java.io.FileDescriptor {
    val cloexec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) OsConstants.O_CLOEXEC else 0
    val flags = (if (writable) OsConstants.O_RDWR else OsConstants.O_RDONLY) or
        OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or cloexec
    while (true) {
        try {
            return Os.open(file.absolutePath, flags, 0)
        } catch (e: ErrnoException) {
            if (e.errno != OsConstants.EINTR) throw IOException("Cannot open existing archive", e)
        }
    }
}

/** Host-only counterpart. Android verifies the actual descriptor using fstat; on JVM
 * we can compare the path before/after a no-create, no-follow channel open. */
private class HostDirectSource(
    override val archive: File,
    private val expected: DirectSourceIdentity,
    override val writable: Boolean
) : LowSpaceArchiveAccess {
    override val device = expected.device
    override val inode = expected.inode
    override val identity = expected.toString()

    private val channel = if (writable) {
        FileChannel.open(archive.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
    } else {
        FileChannel.open(archive.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
    }

    init {
        try {
            if (!verifyNamedSource()) refuseSource()
        } catch (e: Throwable) {
            runCatching { channel.close() }
            throw e
        }
    }

    override fun verifyNamedSource(): Boolean =
        runCatching { directNamedIdentity(archive) == expected }.getOrDefault(false)

    override val length: Long get() = channel.size()

    override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
        val bytes = ByteBuffer.wrap(buffer, dstOffset, count)
        var pos = offset
        while (bytes.hasRemaining()) {
            val n = channel.read(bytes, pos)
            if (n <= 0) throw EOFException("Archive descriptor ended during a positioned read")
            pos += n
        }
    }

    override fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int) {
        check(writable)
        val bytes = ByteBuffer.wrap(buffer, srcOffset, count)
        var pos = offset
        while (bytes.hasRemaining()) {
            val n = channel.write(bytes, pos)
            if (n <= 0) throw IOException("Archive descriptor made no progress")
            pos += n
        }
    }

    override fun truncate(newLength: Long) {
        check(writable)
        require(newLength in 0..length)
        channel.truncate(newLength)
    }

    override fun sync() {
        channel.force(true)
    }

    override fun close() = channel.close()
}
