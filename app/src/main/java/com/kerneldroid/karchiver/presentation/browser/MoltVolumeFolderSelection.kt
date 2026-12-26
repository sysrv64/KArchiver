package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.lowspace.MoltClassicZipAccess
import com.kerneldroid.karchiver.data.lowspace.MoltSplitArchiveAccess
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale

/** Resolve only the folders deliberately added by the user. The engine still
 * authenticates the resulting ordered vector, archive geometry and identity. */
internal object MoltVolumeFolderSelection {
    const val MAX_FOLDERS = 128
    private const val MAX_SCANNED = 250_000

    fun resolve(
        anchor: File, folders: List<File>, isCancelled: () -> Boolean = { false },
        allowed: (File) -> Boolean
    ): List<File>? = runCatching {
        val first = anchor.canonicalFile
        require(first.isAbsolute && !Files.isSymbolicLink(anchor.toPath()) && allowed(anchor) && allowed(first) &&
            folders.isNotEmpty() && folders.size <= MAX_FOLDERS && folders.all(allowed))
        val directFolders = folders.map { it.canonicalFile }.distinct()
        require(requireNotNull(first.parentFile) in directFolders)
        val raw = MoltSplitArchiveAccess.isFirst(first.name)
        require(raw || MoltClassicZipAccess.isFinal(first.name))
        val maxData = if (raw) MoltSplitArchiveAccess.MAX_PARTS else MoltClassicZipAccess.MAX_PARTS - 1
        val expected = (1..maxData).associateBy { number ->
            if (raw) MoltSplitArchiveAccess.partName(first, number).name
            else MoltClassicZipAccess.partName(first, number - 1, maxData + 1).name
        }
        val names = expected.keys.associateBy { it.lowercase(Locale.ROOT) }
        val found = sortedMapOf<Int, File>()
        var finalFile: File? = null
        var scanned = 0
        // This pattern detects out-of-range or noncanonical numeric aliases,
        // not unrelated archive names.
        val rawSuffix = if (first.name.endsWith(".rar", true)) first.name.takeLast(4) else ""
        val rawStem = if (raw) first.name.dropLast(rawSuffix.length).trimEnd { it in '0'..'9' } else ""
        val classicStem = if (!raw) first.name.dropLast(3) + "z" else ""
        fun belongs(name: String): Boolean {
            val prefix = if (raw) rawStem else classicStem
            val suffix = if (raw) rawSuffix else ""
            if (!name.startsWith(prefix, true) || !name.endsWith(suffix, true) ||
                name.length <= prefix.length + suffix.length) return false
            return name.substring(prefix.length, name.length - suffix.length).all { it in '0'..'9' }
        }
        for (folder in directFolders) {
            require(!isCancelled())
            require(allowed(folder) && Files.isDirectory(folder.toPath(), LinkOption.NOFOLLOW_LINKS))
            Files.newDirectoryStream(folder.toPath()).use { children ->
                for (child in children) {
                    require(++scanned <= MAX_SCANNED)
                    if (scanned % 256 == 0) require(!isCancelled())
                    val name = child.fileName.toString()
                    val finalMatch = !raw && name.equals(first.name, true)
                    if (!finalMatch && !belongs(name)) continue
                    val path = child.toFile()
                    require(path.canonicalFile == path && Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS) &&
                        allowed(path) && path.canRead() && path.canWrite())
                    if (finalMatch) {
                        require(name == first.name && finalFile == null)
                        finalFile = path
                    } else {
                        val exact = requireNotNull(names[name.lowercase(Locale.ROOT)])
                        require(exact == name)
                        val index = expected.getValue(exact)
                        require(found.put(index, path) == null)
                    }
                }
            }
        }
        require(found.isNotEmpty() && found.keys.toList() == (1..found.size).toList())
        if (raw) {
            require(found.size >= 2 && found[1] == first)
            found.values.toList()
        } else {
            require(finalFile == first)
            found.values.toList() + first
        }
    }.getOrNull()
}
