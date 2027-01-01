package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.bestEffort
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption

/**
 * A copy-fallback destination is created once, exclusively. On Android the
 * actual writable descriptor proves ownership with fstat, not a later path
 * lookup. An uncertain path is never auto-removed. Host Java has no supported
 * FileChannel fstat accessor, so it conservatively retains failed partial
 * outputs rather than asserting that pathname-only identity is ownership.
 */
internal abstract class MoltExclusiveOutput : Closeable {
    abstract val file: File
    abstract val identity: DirectSourceIdentity
    abstract val stream: OutputStream
    protected abstract val descriptorIdentityProven: Boolean
    abstract fun sync()
    abstract fun verifyNamed(expectedSize: Long? = null): Boolean

    fun restoreModifiedTime(millis: Long?, length: Long) {
        if (millis != null && descriptorIdentityProven && verifyNamed(length)) {
            MoltFileTimes.NewFileTimestamp(identity, millis).restore(file, length)
        }
    }

    /** Call only on an incomplete copy, before closing the opened descriptor.
     * Holding the original FD prevents inode reuse while checking the path.
     * Noncooperative external rename/unlink races are not a filesystem lock. */
    fun removeIncompleteIfOwned(): Boolean {
        if (!descriptorIdentityProven || !verifyNamed() || Files.isSymbolicLink(file.toPath()) ||
            file.canonicalFile != file
        ) return false
        Files.delete(file.toPath())
        file.parentFile?.let(::fsyncDir)
        return true
    }

    companion object {
        fun create(file: File): MoltExclusiveOutput {
            if (!file.isAbsolute || file.canonicalFile != file || Files.isSymbolicLink(file.toPath())) {
                throw LowSpaceException(LowSpaceFailure.UNSAFE_DESTINATION, "Unsafe exclusive output path")
            }
            return if (Build.VERSION.SDK_INT > 0) AndroidOutput.create(file) else HostOutput.create(file)
        }
    }
}

private class AndroidOutput(
    override val file: File,
    private val descriptor: ParcelFileDescriptor,
    override val identity: DirectSourceIdentity
) : MoltExclusiveOutput() {
    override val descriptorIdentityProven = true
    override val stream = object : OutputStream() {
        override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
        override fun write(bytes: ByteArray, offset: Int, count: Int) {
            require(offset >= 0 && count >= 0 && offset <= bytes.size - count)
            var at = 0
            while (at < count) {
                val sent = outputIo { Os.write(descriptor.fileDescriptor, bytes, offset + at, count - at) }
                if (sent <= 0) throw IOException("Exclusive output descriptor made no progress")
                at += sent
            }
        }
    }

    override fun sync() = outputIo { Os.fsync(descriptor.fileDescriptor) }

    override fun verifyNamed(expectedSize: Long?): Boolean = try {
        val stat = outputIo { Os.fstat(descriptor.fileDescriptor) }
        stat.directIdentity() == identity && (expectedSize == null || stat.st_size == expectedSize) &&
            directNamedIdentity(file) == identity
    } catch (_: Exception) {
        false
    }

    override fun close() = descriptor.close()

    companion object {
        fun create(file: File): AndroidOutput {
            val cloexec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) OsConstants.O_CLOEXEC else 0
            val flags = OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or
                OsConstants.O_NOFOLLOW or cloexec
            val fd = try {
                // Match FileChannel CREATE_NEW's usual 0666 subject to umask.
                Os.open(file.path, flags, 438)
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EEXIST) throw FileAlreadyExistsException(file.path)
                throw IOException("Could not create exclusive output", e)
            }
            val descriptor = try {
                ParcelFileDescriptor.dup(fd)
            } finally {
                Os.close(fd)
            }
            try {
                val stat = outputIo { Os.fstat(descriptor.fileDescriptor) }
                val created = AndroidOutput(file, descriptor, stat.directIdentity())
                if (!created.verifyNamed(0L)) {
                    throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "New output was replaced during creation")
                }
                return created
            } catch (failure: Throwable) {
                bestEffort { descriptor.close() }
                // No subsequent path operation is authorized by a failed
                // initial identity proof.
                throw failure
            }
        }
    }
}

private class HostOutput(
    override val file: File,
    private val channel: FileChannel,
    override val identity: DirectSourceIdentity
) : MoltExclusiveOutput() {
    override val descriptorIdentityProven = false
    override val stream: OutputStream = Channels.newOutputStream(channel)
    override fun sync() = channel.force(true)
    override fun verifyNamed(expectedSize: Long?): Boolean = runCatching {
        (expectedSize == null || (channel.size() == expectedSize && Files.size(file.toPath()) == expectedSize)) &&
            directNamedIdentity(file) == identity
    }.getOrDefault(false)
    override fun close() = channel.close()

    companion object {
        fun create(file: File): HostOutput {
            val channel = FileChannel.open(file.toPath(), StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
            try {
                val created = HostOutput(file, channel, directNamedIdentity(file))
                if (!created.verifyNamed(0L)) throw LowSpaceException(
                    LowSpaceFailure.SOURCE_CHANGED, "New output was replaced during creation"
                )
                return created
            } catch (failure: Throwable) {
                bestEffort { channel.close() }
                throw failure
            }
        }
    }
}

private inline fun <T> outputIo(block: () -> T): T {
    while (true) {
        try { return block() }
        catch (e: ErrnoException) {
            if (e.errno != OsConstants.EINTR) throw IOException("Exclusive output descriptor I/O failed", e)
        }
    }
}
