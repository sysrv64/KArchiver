package com.kerneldroid.karchiver.data.isolation

import android.annotation.TargetApi
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import com.kerneldroid.karchiver.data.lowspace.moltDescriptorStatusFlags
import java.io.FileDescriptor

@TargetApi(29)
internal object ZipInspectionDescriptor {
    fun readOnlyRegular(pfd: ParcelFileDescriptor): StructStat? {
        val flags = moltDescriptorStatusFlags(pfd) ?: return null
        if (flags and OsConstants.O_ACCMODE != OsConstants.O_RDONLY ||
            flags and OsConstants.O_APPEND != 0) return null
        return Os.fstat(pfd.fileDescriptor).takeIf { OsConstants.S_ISREG(it.st_mode) }
    }

    fun writeOnlyPipe(pfd: ParcelFileDescriptor): Boolean {
        val flags = moltDescriptorStatusFlags(pfd) ?: return false
        return flags and OsConstants.O_ACCMODE == OsConstants.O_WRONLY &&
            OsConstants.S_ISFIFO(Os.fstat(pfd.fileDescriptor).st_mode)
    }

    fun admitted(fd: FileDescriptor, stat: StructStat): Boolean {
        if (stat.st_size < 22) return false
        val length = minOf(stat.st_size, ClassicZipInspectionPolicy.MAX_EOCD_WINDOW.toLong()).toInt()
        val tail = ByteArray(length)
        val start = stat.st_size - length
        var position = 0
        while (position < length) {
            val n = Os.pread(fd, tail, position, length - position, start + position)
            if (n <= 0) return false
            position += n
        }
        return ClassicZipInspectionPolicy.admitted(tail, stat.st_size)
    }

    // Advisory concurrent-change detection, not a claim of immutable file contents.
    fun unchanged(a: StructStat, b: StructStat): Boolean =
        a.st_dev == b.st_dev && a.st_ino == b.st_ino && a.st_size == b.st_size &&
            a.st_mtim.tv_sec == b.st_mtim.tv_sec && a.st_mtim.tv_nsec == b.st_mtim.tv_nsec &&
            a.st_ctim.tv_sec == b.st_ctim.tv_sec && a.st_ctim.tv_nsec == b.st_ctim.tv_nsec
}
