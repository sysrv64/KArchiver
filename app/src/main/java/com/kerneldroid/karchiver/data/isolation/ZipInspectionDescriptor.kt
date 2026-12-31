package com.kerneldroid.karchiver.data.isolation

import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.FileDescriptor

internal object ZipInspectionDescriptor {
    fun readOnlyRegular(fd: FileDescriptor): StructStat? {
        val flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0)
        if (flags and OsConstants.O_ACCMODE != OsConstants.O_RDONLY ||
            flags and OsConstants.O_APPEND != 0) return null
        return Os.fstat(fd).takeIf { OsConstants.S_ISREG(it.st_mode) }
    }

    fun writeOnlyPipe(fd: FileDescriptor): Boolean {
        val flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0)
        return flags and OsConstants.O_ACCMODE == OsConstants.O_WRONLY &&
            OsConstants.S_ISFIFO(Os.fstat(fd).st_mode)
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
