package com.kerneldroid.karchiver.data.elevation

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.kerneldroid.karchiver.data.lowspace.LowSpaceFormatDetector
import com.kerneldroid.karchiver.data.lowspace.MoltSplitArchiveAccess
import java.io.Closeable
import java.io.File

/** Existing, owner-selected archive only; ownership of the live descriptor transfers to the caller. */
internal class PrivilegedLowSpaceSource(
    val archive: File,
    val descriptor: ParcelFileDescriptor,
    val actorId: String,
    val device: Long,
    val inode: Long,
    val writable: Boolean,
    /** Manager and service identity for short-lived, read-only observation leases. Never persisted. */
    val serviceSession: Any,
    private val verifyName: () -> Boolean
) : Closeable {
    val identity: String get() = "$actorId:$device:$inode"

    /** Checks consent, the original broker and the currently named inode; call on IO. */
    fun verifyNamedSource(): Boolean = verifyName()

    override fun close() = descriptor.close()
}

// AOSP assigns each Android user a separate 100,000-UID range.
private const val ANDROID_UID_USER_RANGE = 100_000
private val appPackageName = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+")

/**
 * Only the requesting app user's canonical emulated-storage Android/data or
 * Android/obb archives. No alternate prefixes, volumes, or OS/private roots.
 */
internal fun lowSpaceSourceComponents(path: String, appUid: Int): List<String>? {
    if (appUid < 10_000 || !path.startsWith('/') ||
        path.toByteArray(Charsets.UTF_8).size > 4096 || path.any(Char::isISOControl)
    ) return null
    val names = path.removePrefix("/").split('/')
    if (names.size !in 7..64 || names.any {
            it.isEmpty() || it == "." || it == ".." ||
                it.toByteArray(Charsets.UTF_8).size > 255
        }
    ) return null
    val user = (appUid / ANDROID_UID_USER_RANGE).toString()
    if (names[0] != "storage" || names[1] != "emulated" || names[2] != user ||
        names[3] != "Android" || (names[4] != "data" && names[4] != "obb") ||
        !appPackageName.matches(names[5]) ||
        !LowSpaceFormatDetector.supportsName(names.last()) ||
        // Numbered sets require a single direct actor and every pinned volume.
        MoltSplitArchiveAccess.isDottedPart(names.last())
    ) return null
    return names
}

/**
 * Call only inside an authorized filesystem broker. Walk path components from
 * pinned directories. The /proc references below are to this process's own
 * directory FDs, never to user-supplied proc paths. No create or truncate flags.
 */
internal fun openPinnedLowSpaceSource(
    path: String,
    appUid: Int,
    writable: Boolean
): ParcelFileDescriptor? {
    val names = lowSpaceSourceComponents(path, appUid) ?: return null
    val cloexec = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
        OsConstants.O_CLOEXEC
    } else 0
    val directoryFlags = OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or
        cloexec or OsConstants.O_NONBLOCK
    val leafFlags = (if (writable) OsConstants.O_RDWR else OsConstants.O_RDONLY) or
        OsConstants.O_NOFOLLOW or cloexec or OsConstants.O_NONBLOCK
    return try {
        var directory = ParcelFileDescriptor.open(File("/"), ParcelFileDescriptor.MODE_READ_ONLY)
        try {
            for (name in names.dropLast(1)) {
                val next = Os.open("/proc/self/fd/${directory.fd}/$name", directoryFlags, 0)
                val child = try {
                    if (!OsConstants.S_ISDIR(Os.fstat(next).st_mode)) return null
                    ParcelFileDescriptor.dup(next)
                } finally {
                    Os.close(next)
                }
                val previous = directory
                directory = child
                previous.close()
            }
            val fd = Os.open("/proc/self/fd/${directory.fd}/${names.last()}", leafFlags, 0)
            try {
                val st = Os.fstat(fd)
                if (!OsConstants.S_ISREG(st.st_mode) || st.st_nlink != 1L) return null
                Os.lseek(fd, 0L, OsConstants.SEEK_CUR)
                ParcelFileDescriptor.dup(fd)
            } finally {
                Os.close(fd)
            }
        } finally {
            directory.close()
        }
    } catch (_: Exception) {
        null
    }
}
