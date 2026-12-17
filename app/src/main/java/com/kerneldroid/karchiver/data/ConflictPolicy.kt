package com.kerneldroid.karchiver.data

import java.io.File
import java.util.Locale

enum class ConflictPolicy { REPLACE, SKIP, KEEP_BOTH }

data class CopyItem(
    val source: File,
    val destName: String,
    // Exact-copy callers opt into replacement by design. A conflict-dialog
    // transfer only permits it for names in the snapshot the user approved.
    val replaceExisting: Boolean = true
)

fun conflictsAmong(existingNames: Set<String>, candidates: List<String>): List<String> {
    val seen = existingNames.mapTo(HashSet(existingNames.size)) { it.lowercase(Locale.ROOT) }
    return candidates.filter { it.isNotEmpty() && !seen.add(it.lowercase(Locale.ROOT)) }
        .distinctBy { it.lowercase(Locale.ROOT) }
}

fun uniqueName(name: String, taken: Set<String>): String =
    unusedName(name, taken.mapTo(HashSet(taken.size)) { it.lowercase(Locale.ROOT) })

// Most local Android filesystems limit a path component to 255 UTF-8 bytes.
// Keep the counter and extension; never split a supplementary code point.
private fun String.fitUtf8(limit: Int): String {
    var bytes = 0
    var index = 0
    while (index < length) {
        val codePoint = codePointAt(index)
        val width = when {
            codePoint <= 0x7f -> 1
            codePoint <= 0x7ff -> 2
            codePoint <= 0xffff -> 3
            else -> 4
        }
        if (bytes + width > limit) break
        bytes += width
        index += Character.charCount(codePoint)
    }
    return substring(0, index)
}

private fun unusedName(
    name: String,
    takenLower: Set<String>,
    nextSuffix: MutableMap<String, Long>? = null,
    fixedExtension: String? = null,
    componentLimit: Int = 255
): String {
    val key = name.lowercase(Locale.ROOT)
    if (key !in takenLower) return name
    val dot = if (fixedExtension == null) name.lastIndexOf('.') else name.length - fixedExtension.length
    val base = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    // A finite set always has a free suffix. Never return a known collision.
    var counter = nextSuffix?.get(key) ?: 1L
    while (true) {
        val suffix = " ($counter)"
        val maxBytes = componentLimit - suffix.length
        val extension = ext.fitUtf8(maxBytes - 4)
        val candidate = base.fitUtf8(maxBytes - extension.toByteArray().size) + suffix + extension
        counter++
        if (candidate.lowercase(Locale.ROOT) !in takenLower) {
            nextSuffix?.put(key, counter)
            return candidate
        }
    }
}

/** Reserve the whole format suffix, including both pieces of .tar.gz.
 * Re-normalizing the returned name in the service must not change it. */
internal fun uniqueArchiveOutputName(
    raw: String,
    format: CompressFormat,
    existing: Set<String>,
    splitZip: Boolean = false
): String {
    val ext = "." + format.extension
    val split = splitZip && format == CompressFormat.ZIP
    val maxBytes = if (split) 251 else 255 // reserve ".001"
    val stem = normalizeArchiveName(raw, format).removeSuffix(ext)
        .fitUtf8(maxBytes - ext.length).trimEnd('.', ' ', '\t').ifEmpty { "archive" }
    val taken = existing.mapTo(HashSet(existing.size)) { it.lowercase(Locale.ROOT) }
    if (split) {
        for (entry in existing) {
            val base = entry.dropLast(4)
            if (isSplitVolumeOf(entry, base)) taken.add(base.lowercase(Locale.ROOT))
        }
    }
    return unusedName(stem + ext, taken, fixedExtension = ext, componentLimit = maxBytes)
}

fun buildCopyPlan(
    sources: List<File>,
    existingNames: Set<String>,
    policy: ConflictPolicy,
    destDir: File? = null
): List<CopyItem> {
    val existing = existingNames.mapTo(HashSet(existingNames.size)) { it.lowercase(Locale.ROOT) }
    // Reserve original names up front so generated suffixes never steal a later
    // source's name. Replace may overwrite an old destination, not a batch peer.
    val reserved = sources.mapTo(HashSet(existing)) { it.name.lowercase(Locale.ROOT) }
    val planned = HashSet<String>()
    val nextSuffix = HashMap<String, Long>()
    val dest = destDir?.absoluteFile?.normalize()
    if (policy == ConflictPolicy.REPLACE && dest != null) {
        // A search result can already live in the destination. Keep it in place
        // even if a different selected file with the same name comes first.
        sources.filter { it.absoluteFile.parentFile?.normalize() == dest }
            .mapTo(planned) { it.name.lowercase(Locale.ROOT) }
    }
    return sources.mapNotNull { source ->
        val key = source.name.lowercase(Locale.ROOT)
        val duplicate = !planned.add(key)
        when {
            policy == ConflictPolicy.REPLACE && dest != null &&
                source.absoluteFile.parentFile?.normalize() == dest -> null
            policy == ConflictPolicy.SKIP && (duplicate || key in existing) -> null
            duplicate || (policy == ConflictPolicy.KEEP_BOTH && key in existing) -> {
                val renamed = unusedName(source.name, reserved, nextSuffix)
                reserved.add(renamed.lowercase(Locale.ROOT))
                CopyItem(source, renamed, replaceExisting = false)
            }
            else -> CopyItem(source, source.name, replaceExisting = policy == ConflictPolicy.REPLACE && key in existing)
        }
    }
}

fun topLevelNames(entryNames: List<String>): List<String> = entryNames
    .mapNotNull { raw ->
        raw.trim().trimStart('/').substringBefore('/').takeIf { it.isNotEmpty() }
    }
    .distinct()
