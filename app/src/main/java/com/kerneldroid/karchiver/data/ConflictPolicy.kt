package com.kerneldroid.karchiver.data

import java.io.File
import java.util.Locale

enum class ConflictPolicy { REPLACE, SKIP, KEEP_BOTH }

data class CopyItem(val source: File, val destName: String)

fun conflictsAmong(existingNames: Set<String>, candidates: List<String>): List<String> {
    val existingLower = existingNames.mapTo(HashSet(existingNames.size)) { it.lowercase(Locale.ROOT) }
    return candidates.filter { it.isNotEmpty() && existingLower.contains(it.lowercase(Locale.ROOT)) }.distinct()
}

fun uniqueName(name: String, taken: Set<String>): String {
    val takenLower = taken.mapTo(HashSet(taken.size)) { it.lowercase(Locale.ROOT) }
    if (name.lowercase(Locale.ROOT) !in takenLower) return name
    val dot = name.lastIndexOf('.')
    val base = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    var counter = 1
    while (counter < 9999) {
        val candidate = "$base ($counter)$ext"
        if (candidate.lowercase(Locale.ROOT) !in takenLower) return candidate
        counter++
    }
    return name
}

fun buildCopyPlan(
    sources: List<File>,
    existingNames: Set<String>,
    policy: ConflictPolicy
): List<CopyItem> {
    val taken = existingNames.toMutableSet()
    val takenLower = existingNames.mapTo(HashSet(existingNames.size)) { it.lowercase(Locale.ROOT) }
    return sources.mapNotNull { source ->
        val lower = source.name.lowercase(Locale.ROOT)
        when {
            lower !in takenLower -> {
                taken.add(source.name)
                takenLower.add(lower)
                CopyItem(source, source.name)
            }
            policy == ConflictPolicy.REPLACE -> CopyItem(source, source.name)
            policy == ConflictPolicy.SKIP -> null
            else -> {
                val renamed = uniqueName(source.name, taken)
                taken.add(renamed)
                takenLower.add(renamed.lowercase(Locale.ROOT))
                CopyItem(source, renamed)
            }
        }
    }
}

fun topLevelNames(entryNames: List<String>): List<String> = entryNames
    .mapNotNull { raw ->
        raw.trim().trimStart('/').substringBefore('/').takeIf { it.isNotEmpty() }
    }
    .distinct()
