package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.data.isolation.ArchiveInspectionPolicy
import com.kerneldroid.karchiver.data.isolation.ArchiveInspectionStatus
import com.kerneldroid.karchiver.data.isolation.IsolatedInspectionException
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Resolve only siblings of the selected file. A worker cannot ask for additional files. */
internal object IsolatedVolumes {
    private val classic = Regex("""(?i)^(.+)\.(zip|rar|z[0-9]+|r[0-9]{2,})$""")
    private val part = Regex("""(?i)^(.+)\.part([0-9]+)\.rar$""")
    private val numbered = Regex("""^(.+)\.([0-9]+)$""")

    fun probes(name: String): List<String> = when {
        name.endsWith(".rar", true) -> listOf(".r00", ".R00").map { name.dropLast(4) + it }
        else -> IsolatedArchiveSourcePolicy.classicFirstParts(name)
    }

    suspend fun local(file: File): List<File> {
        val parent = file.absoluteFile.parentFile ?: invalid()
        if (!IsolatedArchiveSourcePolicy.explicitSplit(file.name)) {
            if (probes(file.name).none { Files.exists(File(parent, it).toPath(), LinkOption.NOFOLLOW_LINKS) }) return listOf(file)
        }
        val context = currentCoroutineContext()
        return Files.newDirectoryStream(parent.toPath()).use { listing ->
            resolve(file.name, listing.asSequence().map { context.ensureActive(); it.fileName.toString() }).map { File(parent, it) }
        }
    }

    fun resolve(selected: String, siblings: Sequence<String>): List<String> {
        val rar = part.matchEntire(selected)
        val classicMatch = classic.matchEntire(selected)
        val numeric = numbered.matchEntire(selected)
        val prefix: String
        val suffix: String
        var first = 1
        var anchor: String? = null
        var zip = false
        var numericWidth = 0
        when {
            rar != null -> {
                prefix = rar.groupValues[1] + ".part"
                suffix = ".rar"
            }
            classicMatch != null -> {
                val stem = classicMatch.groupValues[1]
                zip = classicMatch.groupValues[2].startsWith("z", true)
                prefix = stem + if (zip) ".z" else ".r"
                suffix = ""
                anchor = stem + if (zip) ".zip" else ".rar"
                if (!zip) first = 0
            }
            numeric != null && IsolatedArchiveSourcePolicy.explicitSplit(selected) -> {
                prefix = numeric.groupValues[1] + "."
                suffix = ""
                numericWidth = numeric.groupValues[2].length
            }
            else -> invalid()
        }
        val parts = sortedMapOf<Int, String>()
        var end: String? = null
        for (name in siblings) {
            if (anchor != null && name.equals(anchor, true)) {
                if (end != null) invalid()
                end = name
                continue
            }
            if (!name.startsWith(prefix, true) || !name.endsWith(suffix, true) ||
                name.length <= prefix.length + suffix.length) continue
            val digits = name.substring(prefix.length, name.length - suffix.length)
            if (!digits.all { it in '0'..'9' }) continue
            // Ignore unrelated long date suffixes such as .zip.2026. An
            // in-range alias (e.g. .01 and .001) is always ambiguous.
            if (numericWidth > 0 && digits.length > maxOf(3, numericWidth) &&
                (digits.toIntOrNull() ?: Int.MAX_VALUE) > ArchiveInspectionPolicy.MAX_INPUTS) continue
            val number = digits.toIntOrNull() ?: invalid()
            if (number < first || parts.put(number, name) != null) invalid()
            if (parts.size > ArchiveInspectionPolicy.MAX_INPUTS) limit()
        }
        if (parts.keys.withIndex().any { (i, n) -> i + first != n }) invalid()
        // Derive padding from the first part so .99 -> .100 works even
        // when discovery starts at .100. Reject mixed numbering schemes.
        val width = parts[first]?.let { it.length - prefix.length - suffix.length } ?: invalid()
        if (parts.any { (n, name) ->
                name.length != prefix.length + maxOf(width, n.toString().length) + suffix.length
            }) invalid()
        val ordered = parts.values.toMutableList()
        if (anchor != null) ordered.add(if (zip) ordered.size else 0, end ?: invalid())
        if (ordered.size > ArchiveInspectionPolicy.MAX_INPUTS) limit()
        if (ordered.size < 2 || selected !in ordered ||
            ordered.any { !ArchiveInspectionPolicy.acceptsNameHint(it) }) invalid()
        return ordered
    }

    private fun invalid(): Nothing = throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
    private fun limit(): Nothing = throw IsolatedInspectionException(ArchiveInspectionStatus.LIMIT)
}
