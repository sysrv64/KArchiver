// SPDX-License-Identifier: GPL-3.0-only
package com.kerneldroid.karchiver.data.elevation

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Open each ancestor relative to its pinned parent so an intermediate symlink cannot change scope.
 * Only the last directory may be missing. There is no writable or creating open in this walk. */
private fun pinSpaceDirectory(path: String): Pair<ParcelFileDescriptor, Boolean>? {
    var parent = ParcelFileDescriptor.open(File("/"), ParcelFileDescriptor.MODE_READ_ONLY)
    var transferred = false
    try {
        val names = path.removePrefix("/").split('/')
        for ((i, name) in names.withIndex()) {
            val next = try {
                Os.open("/proc/self/fd/${parent.fd}/$name",
                    OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW, 0)
            } catch (e: ErrnoException) {
                if (i != names.lastIndex || e.errno != OsConstants.ENOENT) return null
                transferred = true
                return parent to true
            }
            val child = try {
                if (!OsConstants.S_ISDIR(Os.fstat(next).st_mode)) return null
                ParcelFileDescriptor.dup(next)
            } finally { Os.close(next) }
            val prev = parent
            parent = child
            prev.close()
        }
        transferred = true
        return parent to false
    } finally {
        if (!transferred) parent.close()
    }
}

internal fun observeBrokerDirectory(path: String): LongArray? {
    try {
        val (descriptor, missing) = pinSpaceDirectory(path) ?: return null
        return descriptor.use {
            val fdPath = "/proc/self/fd/${it.fd}"
            if (!Os.access(fdPath, OsConstants.W_OK or OsConstants.X_OK)) return null
            val st = Os.fstat(it.fileDescriptor)
            fun state(): Long = if (missing) 0L else Files.newDirectoryStream(File(fdPath).toPath()).use { entries ->
                if (entries.iterator().hasNext()) 2L else 1L
            }
            val before = state()
            val fs = Os.fstatvfs(it.fileDescriptor)
            if (fs.f_flag and OsConstants.ST_RDONLY.toLong() != 0L) return null
            val (again, nowMissing) = pinSpaceDirectory(path) ?: return null
            again.use { peer ->
                val named = Os.fstat(peer.fileDescriptor)
                if (missing != nowMissing || st.st_dev != named.st_dev || st.st_ino != named.st_ino || before != state()) null
                else longArrayOf(st.st_dev, st.st_ino, fs.f_bavail, fs.f_blocks, fs.f_frsize, fs.f_bsize, before)
            }
        }
    } catch (_: Exception) { return null }
}

/** Reject unconfigured routes. In particular "root" never borrows a non-root Binder or starts su. */
internal suspend fun probeElevatedSpace(directory: File, elevationMode: String): ElevatedSpaceBudget? =
    withContext(Dispatchers.IO) {
        try {
            val path = directory.path
            if (!directory.isAbsolute || !canUseElevatedForPath(path, write = true)) return@withContext null
            val snapshot = when (elevationMode) {
                "shizuku" -> ShizukuEngine.spaceBudget(path)
                "nightzuku" -> NightzukuEngine.spaceBudget(path)
                "root" -> RootEngine.spaceBudget(path)
                else -> null
            }
            snapshot?.takeIf { canUseElevatedForPath(path, write = true) }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    }
