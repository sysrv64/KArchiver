package com.kerneldroid.karchiver.data.lowspace

import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Resolve only platform-owned ancestors of the framework's application data directory.
 * Do not legitimize a symlink at the package or no_backup component. Child WAL and
 * staging checks still run. Never use this for an archive, destination or provider path.
 * All journal filenames and contents remain in the original no-backup directory. */
internal fun Context.moltPrivateJournalDirectory(): File =
    resolveMoltPrivateJournalDirectory(dataDir, noBackupFilesDir)

internal fun resolveMoltPrivateJournalDirectory(data: File, reported: File): File {
    if (!data.isAbsolute || reported != File(data, "no_backup") ||
        data.toPath().normalize() != data.toPath()) return reported
    val parent = data.parentFile ?: return reported
    return try {
        val canonicalParent = parent.canonicalFile
        if (canonicalParent == parent) return reported
        val packageDir = File(canonicalParent, data.name)
        val candidate = File(packageDir, "no_backup")
        if (Files.isDirectory(packageDir.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            Files.isDirectory(candidate.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            candidate.canonicalFile == candidate &&
            Files.isSameFile(candidate.toPath(), reported.toPath())
        ) candidate else reported
    } catch (_: IOException) {
        // No proof of an alias: retain the original pathname and strict guards.
        reported
    } catch (_: SecurityException) {
        reported
    }
}
