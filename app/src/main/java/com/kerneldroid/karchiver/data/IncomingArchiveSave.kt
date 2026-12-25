package com.kerneldroid.karchiver.data

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

internal data class IncomingArchiveSave(
    val source: File,
    val directory: File,
    val existingNames: Set<String>
) {
    val policy = ConflictPolicy.KEEP_BOTH
    val output: File = File(directory, buildCopyPlan(listOf(source), existingNames, policy, directory).single().destName)
}

/** Resolve only an incoming cache file or a regular file on user storage. Never request elevation. */
internal fun prepareIncomingSave(
    file: File,
    folder: File,
    incoming: File,
    volumes: List<File>
): IncomingArchiveSave {
    val roots = volumes.map { it.canonicalFile.toPath() }
    fun onStorage(path: File) = roots.any { path.toPath().startsWith(it) }
    require(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS))
    val source = file.canonicalFile
    val directory = folder.canonicalFile
    val request = requireNotNull(source.parentFile)
    val staged = request.name.startsWith("open-") && request.parentFile == incoming.canonicalFile
    require(staged || onStorage(source))
    require(source.name == file.name && source.canRead())
    require(onStorage(directory) && directory.isDirectory)
    val names = checkNotNull(directory.list()).toSet()
    return IncomingArchiveSave(source, directory, names).also {
        require(it.output.canonicalFile != source)
    }
}
