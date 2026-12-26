package com.kerneldroid.karchiver.data.lowspace

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** A bounded, read-only list of files already reported by a durable Molt cut.
 * The actual Android media scan is performed after the engine returns. */
internal class MoltCommittedMediaCollector(volumeRoots: List<File>, limit: Int = 2000) {
    private val limit = limit.coerceIn(0, 2000)
    private val roots = volumeRoots.mapNotNull { root ->
        runCatching { root.canonicalFile.takeIf { it.parentFile != null && it.isDirectory }?.toPath() }.getOrNull()
    }.distinct()
    private val files = LinkedHashMap<File, MoltPublishedOutput>()

    fun record(committed: List<File>) {
        for (file in committed) {
            if (files.size >= limit) break
            if (file in files || !isPublicRegularFile(file)) continue
            runCatching { MoltPublishedOutput.read(file, false) }.getOrNull()?.let { files[file] = it }
        }
    }

    fun pathsForScan(): List<String> = files.mapNotNull { (file, stamp) ->
        if (isPublicRegularFile(file) && runCatching { MoltPublishedOutput.read(file, false) == stamp }.getOrDefault(false)) {
            file.path
        } else null
    }

    private fun isPublicRegularFile(file: File): Boolean = runCatching {
        if (!file.isAbsolute || file.canonicalFile != file || !file.canRead() ||
            !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        ) return@runCatching false
        val path = file.toPath()
        val root = roots.filter { path.startsWith(it) && path != it }.minByOrNull { it.nameCount } ?: return@runCatching false
        val relative = root.relativize(path)
        if ((0 until relative.nameCount).any { relative.getName(it).toString().startsWith('.') }) return@runCatching false
        // Reject protected Android subtrees even if a nested root was
        // supplied; ordinary public Android/media remains eligible.
        if ((0 until path.nameCount - 1).any { i ->
                path.getName(i).toString().equals("Android", ignoreCase = true) &&
                    path.getName(i + 1).toString().lowercase(java.util.Locale.ROOT) in setOf("data", "obb", "sandbox")
            }) return@runCatching false
        // Do not ask a media provider to index files whose user explicitly
        // excluded the enclosing directory. An unreadable marker is also not
        // proof of absence. Repeat on pathsForScan in case one was added.
        var ancestor = path.parent
        while (ancestor != null && ancestor.startsWith(root)) {
            if (!Files.notExists(ancestor.resolve(".nomedia"), LinkOption.NOFOLLOW_LINKS)) return@runCatching false
            if (ancestor == root) break
            ancestor = ancestor.parent
        }
        true
    }.getOrDefault(false)
}
