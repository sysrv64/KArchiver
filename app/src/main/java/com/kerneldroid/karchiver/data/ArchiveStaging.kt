package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import com.kerneldroid.karchiver.data.elevation.RootEngine
import java.io.File
import java.nio.file.Files

/** Check the real target before a provider substitutes private staging paths. */
internal fun validateCompressionInputs(
    sources: List<File>,
    output: File,
    splitZip: Boolean,
    isCancelled: () -> Boolean = { false }
) {
    require(sources.isNotEmpty()) { "No sources selected" }
    val target = File(canonicalPathSafe(output))
    val exists = existsLocalNoFollow(target)
    for (source in sources) {
        checkTransferActive(isCancelled)
        val input = File(canonicalPathSafe(source))
        val same = input == target || (exists && runCatching {
            Files.isSameFile(input.toPath(), target.toPath())
        }.getOrDefault(false))
        if (same || (splitZip && input.parentFile == target.parentFile && isSplitVolumeOf(input.name, target.name))) {
            throw ArchiveOutputConflictException()
        }
    }
}

/** Do not let a second selection with the same basename replace the first in cache. */
internal fun archiveInputDir(root: File, index: Int): File =
    File(root, "source-$index").apply {
        check(mkdir()) { "Cannot create archive staging folder" }
    }

internal class ArchiveOutputConflictException :
    IllegalArgumentException("Archive output is also a selected input")

internal class SplitVolumeConflictException :
    IllegalStateException("Cannot publish a split archive over unverified or existing volumes")

internal fun isSplitVolumeOf(name: String, base: String): Boolean {
    if (name.length != base.length + 4 || !name.startsWith("$base.", ignoreCase = true)) return false
    val number = name.takeLast(3)
    return number.all { it in '0'..'9' } && number.toInt() in 1..100
}

// SAF and external file backends cannot replace and roll back a whole set in
// one transaction. Never overwrite an existing set one volume at a time.
internal fun requireFreshSplitOutput(base: String, listing: List<String>?) {
    if (listing == null || listing.any { isSplitVolumeOf(it, base) }) throw SplitVolumeConflictException()
}

/** Keep exact source names, including compound suffixes, and retire partial copies too. */
internal inline fun <T> withArchiveInputSlot(cache: File, fileName: String, block: (File) -> T): T {
    require(fileName.isNotEmpty() && fileName != "." && fileName != ".." && File(fileName).name == fileName)
    cache.mkdirs()
    val dir = Files.createTempDirectory(cache.toPath(), "archive-input-").toFile()
    return try {
        block(File(dir, fileName))
    } finally {
        bestEffort { deleteSingle(dir) }
    }
}

/** Parser staging is not a general privileged file-manager copy operation. */
internal suspend fun stageElevatedArchiveInput(engine: ElevatedFS, archive: File, destination: File): Boolean {
    if (engine !== RootEngine) return engine.copyInto(archive, destination)
    val parent = destination.parentFile ?: return false
    val budget = (availableStorageBytes(parent) - 16L * 1024L * 1024L).coerceAtLeast(0L)
    // An unsafe/oversized source is a final rejection, not permission to
    // retry the same input via the general root copy path.
    return engine.stageFileForAppRead(archive, destination, budget)
}
