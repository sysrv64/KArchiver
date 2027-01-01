package com.kerneldroid.karchiver.data.isolation

import androidx.annotation.RequiresApi
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import com.kerneldroid.karchiver.data.lowspace.moltDescriptorStatusFlags

/** Resource identity and mode checks independent of the archive parser. */
@RequiresApi(29)
internal object ZipInspectionDescriptor {
    fun readOnlyRegular(pfd: ParcelFileDescriptor): StructStat? {
        val flags = moltDescriptorStatusFlags(pfd) ?: return null
        if (flags and OsConstants.O_ACCMODE != OsConstants.O_RDONLY ||
            flags and OsConstants.O_APPEND != 0) return null
        return Os.fstat(pfd.fileDescriptor).takeIf { OsConstants.S_ISREG(it.st_mode) && it.st_size >= 0 }
    }

    // Advisory concurrent-change detection, not a claim of immutable file contents.
    fun unchanged(a: StructStat, b: StructStat): Boolean =
        a.st_dev == b.st_dev && a.st_ino == b.st_ino && a.st_size == b.st_size &&
            a.st_mtim.tv_sec == b.st_mtim.tv_sec && a.st_mtim.tv_nsec == b.st_mtim.tv_nsec &&
            a.st_ctim.tv_sec == b.st_ctim.tv_sec && a.st_ctim.tv_nsec == b.st_ctim.tv_nsec
}
