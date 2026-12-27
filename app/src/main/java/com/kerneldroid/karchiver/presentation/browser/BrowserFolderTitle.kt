package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.storage.AppVolume
import java.io.File

/** Only exact roots receive a volume label; a nested folder keeps its real name. */
internal fun browserFolderTitle(current: File, volumes: List<AppVolume>, internalRoot: File, internalLabel: String): String {
    val path = current.absoluteFile.toPath().normalize()
    val root = volumes.firstOrNull { it.root.absoluteFile.toPath().normalize() == path }
    if (root != null) return if (root.isPrimary) root.label.ifBlank { internalLabel } else root.label.ifBlank { current.name.ifBlank { "/" } }
    if (path == internalRoot.absoluteFile.toPath().normalize()) return internalLabel
    return current.name.ifBlank { "/" }
}
