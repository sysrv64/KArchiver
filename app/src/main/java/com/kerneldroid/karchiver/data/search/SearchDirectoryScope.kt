package com.kerneldroid.karchiver.data.search

import com.kerneldroid.karchiver.data.DirectoryListingResult
import com.kerneldroid.karchiver.data.elevation.isAndroidDataOrObbPath
import com.kerneldroid.karchiver.data.elevation.isAndroidSystemPath
import com.kerneldroid.karchiver.data.isOwnAppExternalDataPath
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Same path exclusion for shallow filename/filter searches and recursive Sift. */
internal fun isExcludedElevatedSearchPath(path: String): Boolean =
    (isAndroidDataOrObbPath(path) && !isOwnAppExternalDataPath(path)) ||
        isAndroidSystemPath(path)

private fun File.isExcludedElevatedSearchFile(): Boolean {
    if (isExcludedElevatedSearchPath(absolutePath)) return true
    // A visible alias must not expose a protected target. Never infer access
    // from an unresolved canonical path when this exclusion is requested.
    return try {
        isExcludedElevatedSearchPath(canonicalPath)
    } catch (_: IOException) {
        true
    } catch (_: SecurityException) {
        true
    }
}

/** Shared directory-listing entry point for ordinary and inactive browser searches. */
internal suspend fun listSearchScopedDirectory(
    directory: File,
    excludeElevated: Boolean,
    list: suspend (allowElevation: Boolean) -> DirectoryListingResult
): DirectoryListingResult {
    if (!excludeElevated) return list(true)
    return withContext(Dispatchers.IO) {
        if (directory.isExcludedElevatedSearchFile()) return@withContext DirectoryListingResult(emptyList())
        // The ordinary repository still honors its normal authorized SAF route,
        // but neither a privileged first choice nor a privileged fallback is used.
        val listing = list(false)
        listing.copy(items = listing.items.filter {
            currentCoroutineContext().ensureActive()
            !it.file.isExcludedElevatedSearchFile()
        })
    }
}
