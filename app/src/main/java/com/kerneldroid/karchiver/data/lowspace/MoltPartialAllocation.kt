package com.kerneldroid.karchiver.data.lowspace

import android.os.Build
import android.system.Os
import com.kerneldroid.karchiver.data.RustBridge
import java.io.File

/** Bounded partial-stream allocation estimates. All ranges are half-open. */
internal object MoltPartialAllocation {
    const val DEFAULT_UNIT = 4096L

    fun unit(fundamental:Long,transfer:Long):Long =
        maxOf(DEFAULT_UNIT,fundamental,transfer).takeIf { it <= 1024L*1024 && it and (it-1L)==0L }
            ?: DEFAULT_UNIT

    // Measure the destination's reported unit each time rather than
    // persisting an assumed block size in the WAL. This remains an
    // advisory estimate: on filesystems without exclusive-allocation
    // proof, shared extents need not actually release the forecast space.
    fun forDirectory(dest: File): Long = runCatching {
        val existing = generateSequence(dest) { it.parentFile }.first { it.isDirectory }
        if (RustBridge.isLoaded()) {
            val native = runCatching { RustBridge.lowspacePartialDirectoryUnit(existing.canonicalPath) }.getOrDefault(0L)
            if (native in DEFAULT_UNIT..1024L * 1024L) return@runCatching unit(native, native)
        }
        if (Build.VERSION.SDK_INT > 0) {
            val stat = Os.statvfs(existing.path)
            unit(stat.f_frsize, stat.f_bsize)
        } else DEFAULT_UNIT
    }.getOrDefault(DEFAULT_UNIT)

    private fun up(bytes:Long,unit:Long):Long =
        ((bytes+unit-1L)/unit)*unit

    /** Charge every block touched by writes, even on an unaligned start. */
    fun range(start:Long,end:Long,unit:Long):Long =
        if (start==end) 0L else up(end,unit) - start/unit*unit

    /** Only complete original blocks past the rounded retained EOF. */
    fun retired(packed:Long,retained:Long,unit:Long):Long =
        (packed/unit*unit - up(retained,unit)).coerceAtLeast(0L)
}
