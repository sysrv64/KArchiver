package com.kerneldroid.karchiver.data.lowspace

import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.IOException

/**
 * Os.fcntlInt was added in API 30. The legacy JNI route performs exactly
 * F_GETFL on an already-open, authorized descriptor, never a path lookup.
 * Absence of either verifier is a refusal, not an assumption of RW access.
 */
internal fun moltDescriptorStatusFlags(descriptor: ParcelFileDescriptor): Int? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
        return LowSpaceRustBridge.descriptorStatusFlagsFd(descriptor.fd)
    }
    while (true) {
        try {
            return Os.fcntlInt(descriptor.fileDescriptor, OsConstants.F_GETFL, 0).takeIf { it >= 0 }
        } catch (e: ErrnoException) {
            if (e.errno != OsConstants.EINTR) throw IOException("Cannot verify archive descriptor mode", e)
        }
    }
}

internal fun moltDescriptorModeAllows(flags: Int?, writable: Boolean): Boolean {
    if (flags == null || flags < 0) return false
    val mode = flags and OsConstants.O_ACCMODE
    return (mode == OsConstants.O_RDONLY || mode == OsConstants.O_RDWR) &&
        (!writable || (mode == OsConstants.O_RDWR && (flags and OsConstants.O_APPEND) == 0))
}
