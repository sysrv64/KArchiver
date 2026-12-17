package com.kerneldroid.karchiver.presentation.browser

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.Locale

private const val MAX_AUTO_DELETE_PARTS = 100

private data class OriginalPart(
    val file: File,
    val key: Any,
    val size: Long,
    val modified: FileTime
)

/**
 * Capture exactly the originals the user saw, before extraction can create
 * matching siblings. A partial, unavailable or changed set is never removed.
 */
internal class ArchiveDeletionPlan private constructor(
    val selected: File,
    private val originals: List<OriginalPart>
) {
    val names = originals.map { it.file.name }

    fun unchangedFiles(): List<File> {
        val current = capture(selected) ?: return emptyList()
        return if (originals == current.originals) originals.map { it.file } else emptyList()
    }

    companion object {
        fun capture(selected: File): ArchiveDeletionPlan? {
            return try {
                val files = collectSplitArchiveVolumes(selected)
                if (files.isEmpty()) null else {
                    val items = files.map { file ->
                        val attr = Files.readAttributes(
                            file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
                        )
                        if (!attr.isRegularFile) return null
                        OriginalPart(file, attr.fileKey() ?: return null, attr.size(), attr.lastModifiedTime())
                    }
                    ArchiveDeletionPlan(selected, items)
                }
            } catch (_: Exception) {
                null
            }
        }
    }
}

private data class Series(
    val prefix: String,
    val suffix: String = "",
    val width: Int = 2,
    val first: Int = 1,
    val anchor: String? = null
)

private val numbered = Regex("""^(.+\.(?:zip|7z)\.)([0-9]+)$""")
private val rarPart = Regex("""^(.+\.part)([0-9]+)\.rar$""")
private val classic = Regex("""^(.+)\.([zr])([0-9]{2,})$""")

private fun volumeSeries(name: String): Series? {
    numbered.matchEntire(name)?.destructured?.let { (prefix, digits) ->
        return Series(prefix, width = digits.length)
    }
    rarPart.matchEntire(name)?.destructured?.let { (prefix, digits) ->
        return Series(prefix, ".rar", width = digits.length)
    }
    classic.matchEntire(name)?.destructured?.let { (stem, letter, digits) ->
        val rar = letter == "r"
        return Series(
            "$stem.$letter", width = digits.length, first = if (rar) 0 else 1,
            anchor = stem + if (rar) ".rar" else ".zip"
        )
    }
    return when {
        name.endsWith(".zip") -> Series(name.dropLast(2), anchor = name)
        name.endsWith(".rar") -> Series(name.dropLast(2), first = 0, anchor = name)
        else -> null
    }
}

internal fun collectSplitArchiveVolumes(file: File): List<File> {
    val name = file.name.lowercase(Locale.ROOT)
    val rule = volumeSeries(name) ?: return listOf(file)
    val parent = file.absoluteFile.parentFile ?: return emptyList()
    val siblings = parent.listFiles() ?: return emptyList()
    val parts = sortedMapOf<Int, File>()
    var anchor: File? = null
    for (candidate in siblings) {
        val leaf = candidate.name.lowercase(Locale.ROOT)
        if (leaf == rule.anchor) {
            if (anchor != null) return emptyList()
            anchor = candidate
            continue
        }
        if (!leaf.startsWith(rule.prefix) || !leaf.endsWith(rule.suffix)) continue
        val digits = leaf.removePrefix(rule.prefix).removeSuffix(rule.suffix)
        if (digits.isEmpty() || !digits.all { it in '0'..'9' }) continue
        val index = digits.toIntOrNull() ?: continue
        if (index > MAX_AUTO_DELETE_PARTS && digits.length != rule.width) continue
        if (index !in rule.first..MAX_AUTO_DELETE_PARTS) return emptyList()
        if (digits != index.toString().padStart(rule.width, '0')) return emptyList()
        if (parts.put(index, candidate) != null) return emptyList()
    }
    if (rule.anchor != null && anchor == null) return emptyList()
    if (parts.isNotEmpty() && (parts.firstKey() != rule.first || parts.lastKey() - rule.first + 1 != parts.size)) {
        return emptyList()
    }
    val all = parts.values.toList() + listOfNotNull(anchor)
    // Large or ambiguous families need explicit manual selection.
    return all.takeIf { it.size <= MAX_AUTO_DELETE_PARTS && file.absoluteFile in it }.orEmpty()
}
