// SPDX-License-Identifier: GPL-3.0-only
package com.kerneldroid.karchiver.data.elevation

import android.os.Build
import android.system.Os
import android.system.OsConstants
import com.kerneldroid.karchiver.data.lowspace.AndroidLowSpaceArchiveAccess
import com.kerneldroid.karchiver.data.space.SpaceStamp
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class BrokerSpaceStamp(
    val file: SpaceStamp, val actor: String, val session: Any, val rootSession: Any?
)

/** Open only a read-only actor-bound descriptor. A plain su shell is not a seekable FD. */
internal suspend fun <T : Any> withSpaceCheckBrokerSource(
    archive: File, elevationMode: String, action: (AndroidLowSpaceArchiveAccess, BrokerSpaceStamp) -> T
): T? = withContext(Dispatchers.IO) {
    // The source adapters rely on API 28+ descriptor checks. No whole-file staging in preflight.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return@withContext null
    val rootFile = if (elevationMode == "root") RootEngine.spaceSource(archive) ?: return@withContext null else null
    val source = when (elevationMode) {
        "shizuku" -> ShizukuEngine.openLowSpaceSource(archive, writable = false)
        "nightzuku" -> NightzukuEngine.openLowSpaceSource(archive, writable = false)
        "root" -> ShizukuEngine.openLowSpaceSource(archive, writable = false, requiredActorId = "shizuku:0")
        else -> null
    } ?: return@withContext null
    // The source owns the descriptor. The adapter below only borrows it within this call.
    source.use {
        try {
            fun stamp(): SpaceStamp? {
                val s = Os.fstat(source.descriptor.fileDescriptor)
                if (s.st_dev != source.device || s.st_ino != source.inode || s.st_nlink != 1L ||
                    !OsConstants.S_ISREG(s.st_mode) || s.st_size <= 0 || !source.verifyNamedSource()
                ) return null
                return SpaceStamp(s.st_dev, s.st_ino, s.st_size, s.st_mtim.tv_sec, s.st_mtim.tv_nsec,
                    s.st_ctim.tv_sec, s.st_ctim.tv_nsec, false)
            }
            val before = stamp() ?: return@withContext null
            if (rootFile != null && (rootFile.device != before.device || rootFile.inode != before.inode ||
                rootFile.length != before.bytes || rootFile.modifiedSeconds != before.modifiedSeconds ||
                rootFile.changedSeconds != before.changedSeconds)) return@withContext null
            val access = AndroidLowSpaceArchiveAccess.fromBroker(source.archive, source.descriptor, source.actorId,
                source.device, source.inode, false, source::verifyNamedSource)
            action(access, BrokerSpaceStamp(before, source.actorId, source.serviceSession, rootFile?.session)).takeIf { before == stamp() &&
                (rootFile == null || rootFile == RootEngine.spaceSource(archive)) }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    }
}
