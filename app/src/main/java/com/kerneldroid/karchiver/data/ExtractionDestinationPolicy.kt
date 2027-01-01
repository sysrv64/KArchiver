package com.kerneldroid.karchiver.data

import java.io.File

/**
 * Routing hint only: a missing destination must not be precreated just to
 * query writability. Admission and creation remain with the native writer.
 */
internal fun mayWriteExtractionDirectory(destination: File): Boolean {
    return try {
        val existing = generateSequence(destination.absoluteFile) { it.parentFile }
            .firstOrNull { it.exists() } ?: return false
        existing.isDirectory && existing.canWrite()
    } catch (_: SecurityException) {
        false
    }
}
