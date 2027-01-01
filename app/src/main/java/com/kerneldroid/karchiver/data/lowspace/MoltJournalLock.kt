package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.bestEffort
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * Cooperative process boundary for the single private Molt WAL. The file is
 * permanent and empty: removing it on release would let a waiter lock the old
 * inode while a new process locks its replacement. It is not recovery state.
 *
 * Local readers share one channel; overlapping Java file locks are illegal
 * even when shared. In particular we must not open and close another channel
 * on a POSIX-locked inode while readers still hold it. No channel or lock is
 * retained after the final lease closes.
 *
 * This guards cooperating app processes on private storage. It does not
 * replace source identity checks, source advisory locks or durable recovery
 * proofs, and cannot constrain an external writer who ignores the protocol.
 */
internal object MoltJournalLock {
    const val NAME = "low-space-zip.operation.lock"
    private const val PRIVATE_MODE = 384 // 0600
    private const val MODE_MASK = 4095 // 07777

    private class Held(
        val write: Boolean,
        val channelOwner: Closeable,
        val lock: FileLock,
        val verify: () -> Unit,
        var leases: Int = 1,
    )

    private data class Identity(val device: Long, val inode: Long)

    private val held = HashMap<File, Held>()

    /**
     * Null means contention. Invalid, unavailable or changed private storage
     * is an I/O failure, never permission to proceed unlocked.
     */
    @Synchronized
    fun tryAcquire(directory: File, write: Boolean): Closeable? {
        val root = lockRoot(directory)
        val path = File(root, NAME)
        val existing = held[path]
        val entry = if (existing != null) {
            if (write || existing.write) return null
            existing.verify()
            existing.leases++
            existing
        } else {
            val opened = if (Build.VERSION.SDK_INT > 0) openAndroid(path, write) else openHost(path, write)
            if (opened == null) return null
            held[path] = opened
            opened
        }
        return object : Closeable {
            private var closed = false
            override fun close() = synchronized(MoltJournalLock) {
                if (closed) return@synchronized
                closed = true
                if (--entry.leases == 0) {
                    held.remove(path)
                    try {
                        entry.lock.release()
                    } catch (_: Exception) {
                        // Closing its channel still releases the OS lock.
                    } finally {
                        // No unlink, no new file open, no retry loop on close.
                        // If close fails, the process retains the lock rather
                        // than deliberately starting another writer.
                        bestEffort { entry.channelOwner.close() }
                    }
                }
            }
        }
    }

    private fun lockRoot(directory: File): File {
        val requested = directory.absoluteFile
        if (requested.toPath().normalize() != requested.toPath() || Files.isSymbolicLink(requested.toPath())) {
            throw IOException("Unsafe Molt operation-lock directory")
        }
        // Android may report a framework-owned ancestor alias. Resolve only
        // the lock location to the same inode; do NOT change the WAL/staging
        // path supplied by the caller or grant that alias write authority.
        val root = requested.canonicalFile
        Files.createDirectories(root.toPath())
        if (root.canonicalFile != root || requested.canonicalFile != root ||
            !Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS) ||
            !Files.isSameFile(requested.toPath(), root.toPath())) {
            throw IOException("Unsafe Molt operation-lock directory")
        }
        return root
    }

    private fun androidIdentity(stat: StructStat): Identity {
        if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1L || stat.st_size != 0L ||
            stat.st_uid != Os.getuid() || (stat.st_mode and MODE_MASK) != PRIVATE_MODE) {
            throw IOException("Unsafe Molt operation-lock file")
        }
        return Identity(stat.st_dev, stat.st_ino)
    }

    private fun openAndroid(path: File, write: Boolean): Held? {
        val before = try {
            androidIdentity(Os.lstat(path.path))
        } catch (e: ErrnoException) {
            if (e.errno != OsConstants.ENOENT) throw IOException("Cannot inspect Molt operation lock", e)
            null
        }
        val cloexec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) OsConstants.O_CLOEXEC else 0
        val fd = Os.open(path.path, OsConstants.O_RDWR or OsConstants.O_CREAT or OsConstants.O_NOFOLLOW or
            OsConstants.O_NONBLOCK or cloexec, PRIVATE_MODE)
        val descriptor = try {
            ParcelFileDescriptor.dup(fd)
        } finally {
            Os.close(fd)
        }
        try {
            val identity = androidIdentity(Os.fstat(descriptor.fileDescriptor))
            val verify = {
                if (androidIdentity(Os.fstat(descriptor.fileDescriptor)) != identity ||
                    androidIdentity(Os.lstat(path.path)) != identity || path.canonicalFile != path ||
                    (before != null && before != identity)) {
                    throw IOException("Molt operation-lock identity changed")
                }
            }
            verify()
            // A single stream owns the duplicate descriptor for the lease.
            // Never close a second descriptor for this inode while locked.
            return if (write) {
                val stream = ParcelFileDescriptor.AutoCloseOutputStream(descriptor)
                acquire(stream.channel, stream, write, verify)
            } else {
                val stream = ParcelFileDescriptor.AutoCloseInputStream(descriptor)
                acquire(stream.channel, stream, write, verify)
            }
        } catch (failure: Throwable) {
            bestEffort { descriptor.close() }
            throw failure
        }
    }

    private fun hostIdentity(path: File): Identity {
        val attrs = Files.readAttributes(path.toPath(), "unix:isRegularFile,nlink,size,mode,uid,dev,ino",
            LinkOption.NOFOLLOW_LINKS)
        val dirOwner = Files.getAttribute(checkNotNull(path.parentFile).toPath(), "unix:uid", LinkOption.NOFOLLOW_LINKS)
        if (attrs["isRegularFile"] != true || (attrs["nlink"] as Number).toLong() != 1L ||
            (attrs["size"] as Number).toLong() != 0L || attrs["uid"] != dirOwner ||
            ((attrs["mode"] as Number).toInt() and MODE_MASK) != PRIVATE_MODE) {
            throw IOException("Unsafe Molt operation-lock file")
        }
        return Identity((attrs["dev"] as Number).toLong(), (attrs["ino"] as Number).toLong())
    }

    private fun openHost(path: File, write: Boolean): Held? {
        // The host backend is used by the JVM regression tests. Use the same
        // kernel file-lock interface and a stable private, nonfollow name.
        // Java FileChannel exposes no portable fstat accessor on the host.
        // Check the named identity before and after open/acquire; the Android
        // production path above proves actual descriptor identity as well.
        try {
            Files.createFile(path.toPath(), PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString("rw-------")))
        } catch (_: FileAlreadyExistsException) {
            // Do not truncate, replace, or follow the existing name.
        }
        val identity = hostIdentity(path)
        val channel = FileChannel.open(path.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS)
        val verify = {
            if (path.canonicalFile != path || hostIdentity(path) != identity || channel.size() != 0L) {
                throw IOException("Molt operation-lock identity changed")
            }
        }
        return acquire(channel, channel, write, verify)
    }

    private fun acquire(channel: FileChannel, owner: Closeable, write: Boolean, verify: () -> Unit): Held? {
        try {
            verify()
            val lock = try {
                channel.tryLock(0, Long.MAX_VALUE, !write)
            } catch (_: OverlappingFileLockException) {
                null
            }
            if (lock == null) {
                owner.close()
                return null
            }
            verify()
            return Held(write, owner, lock, verify)
        } catch (failure: Throwable) {
            bestEffort { owner.close() }
            throw failure
        }
    }
}
