package com.kerneldroid.karchiver.presentation.browser

internal enum class ArchiveFolderTravel { NONE, FORWARD, BACK }

internal fun archiveFolderTravel(from: String, to: String): ArchiveFolderTravel {
    val previous = from.trim('/')
    val next = to.trim('/')
    return when {
        previous == next -> ArchiveFolderTravel.NONE
        next.isEmpty() || previous.startsWith("$next/") -> ArchiveFolderTravel.BACK
        else -> ArchiveFolderTravel.FORWARD
    }
}
