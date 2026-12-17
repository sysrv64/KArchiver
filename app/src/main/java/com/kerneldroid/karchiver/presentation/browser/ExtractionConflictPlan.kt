package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.DirectoryListingResult
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.PreviewEntry
import com.kerneldroid.karchiver.data.canonicalPathSafe
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class ExtractionDestinationUnavailable(cause: Exception? = null) :
    IOException("Cannot check the extraction destination", cause)

internal class ExtractionWouldReplaceSource :
    IOException("An extracted entry would replace the input archive")

/**
 * A missing subfolder is allowed only when its parent can actually be read.
 * A denied or incomplete listing is not evidence that replacement is safe.
 */
internal suspend fun extractionDirectoryEntries(
    directory: File,
    allowNew: Boolean = false,
    list: suspend (File) -> DirectoryListingResult
): List<FileItem> {
    suspend fun inspect(path: File): DirectoryListingResult = try {
        list(path)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw ExtractionDestinationUnavailable(e)
    }

    val result = inspect(directory)
    if (result.accessIssue == null) return result.items
    val parent = directory.parentFile
    if (allowNew && parent != null && result.items.isEmpty()) {
        val siblings = inspect(parent)
        if (siblings.accessIssue == null && siblings.items.none { it.name.equals(directory.name, ignoreCase = true) }) {
            return emptyList()
        }
    }
    throw ExtractionDestinationUnavailable()
}

/** Run on an I/O dispatcher. Comparisons are conservative on case-insensitive volumes. */
internal fun extractionIncludesSource(archive: File, dest: File, entries: List<PreviewEntry>): Boolean {
    val base = File(canonicalPathSafe(dest)).toPath()
    val source = File(canonicalPathSafe(archive)).toPath()
    if (!source.startsWith(base)) return false
    // A .zip.002 companion is input as well, even if the picker used .001.
    val parts = try {
        collectSplitArchiveVolumes(archive)
    } catch (_: SecurityException) {
        emptyList()
    }
    val originals = HashSet<String>()
    for (part in parts + archive) {
        val path = File(canonicalPathSafe(part)).toPath()
        if (path.startsWith(base)) {
            originals.add(base.relativize(path).toFile().invariantSeparatorsPath.lowercase(Locale.ROOT))
        }
    }
    return entries.any { normalizeArchiveEntryPath(it.name).lowercase(Locale.ROOT) in originals }
}

/** Re-read each existing folder at most once after the user chooses Skip. */
internal suspend fun availableExtractionEntries(
    dest: File,
    entries: List<PreviewEntry>,
    list: suspend (File) -> DirectoryListingResult
): List<String> {
    val caller = currentCoroutineContext()
    val cache = HashMap<File, Map<String, FileItem>>()
    suspend fun entriesIn(dir: File): Map<String, FileItem> {
        cache[dir]?.let { return it }
        val items = extractionDirectoryEntries(dir, list = list)
        val byName = HashMap<String, FileItem>(items.size)
        for (item in items) {
            caller.ensureActive()
            if (byName.put(item.name.lowercase(Locale.ROOT), item) != null) {
                // Different documents can have matching display names. Never pick one.
                throw ExtractionDestinationUnavailable()
            }
        }
        cache[dir] = byName
        return byName
    }

    val available = LinkedHashSet<String>()
    for (entry in entries) {
        caller.ensureActive()
        val path = normalizeArchiveEntryPath(entry.name)
        if (path.isEmpty()) continue
        var current = dest
        for (part in path.split('/')) {
            val item = entriesIn(current)[part.lowercase(Locale.ROOT)]
            if (item == null) {
                // Explicit empty directories matter too; an existing directory
                // never becomes a wildcard selection for its conflicting children.
                available.add(path)
                break
            }
            if (!item.isDirectory) break
            current = item.file
        }
    }
    return available.toList()
}
