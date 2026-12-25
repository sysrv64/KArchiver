package com.kerneldroid.karchiver.presentation.home

import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes

internal enum class QuickFolderState { AVAILABLE, MISSING, UNAVAILABLE }

/** Only the configured primary root and its fixed, one-level public directory shortcuts are eligible. */
internal fun quickFolderState(root: File, folder: File): QuickFolderState {
    if (folder != root && (folder.parentFile != root || folder.name in setOf(".", ".."))) {
        return QuickFolderState.UNAVAILABLE
    }
    val path = folder.toPath()
    return try {
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (attrs.isDirectory && Files.isReadable(path) && Files.isExecutable(path)) QuickFolderState.AVAILABLE
        else QuickFolderState.UNAVAILABLE
    } catch (_: NoSuchFileException) {
        // A denied or unmounted volume is not a request to reconstruct its hierarchy.
        if (folder != root && quickFolderState(root, root) == QuickFolderState.AVAILABLE && root.canWrite()) {
            QuickFolderState.MISSING
        } else QuickFolderState.UNAVAILABLE
    } catch (_: IOException) {
        QuickFolderState.UNAVAILABLE
    } catch (_: SecurityException) {
        QuickFolderState.UNAVAILABLE
    }
}

/** Never replace an existing item or recursively create storage roots; tolerate a concurrent mkdir. */
internal fun createQuickFolder(root: File, folder: File): Boolean {
    val state = quickFolderState(root, folder)
    if (state != QuickFolderState.MISSING) return state == QuickFolderState.AVAILABLE
    try {
        Files.createDirectory(folder.toPath())
    } catch (_: FileAlreadyExistsException) {
        // Re-stat rather than accepting a file, symlink or inaccessible directory as success.
    } catch (_: IOException) {
        return false
    } catch (_: SecurityException) {
        return false
    }
    return quickFolderState(root, folder) == QuickFolderState.AVAILABLE
}
