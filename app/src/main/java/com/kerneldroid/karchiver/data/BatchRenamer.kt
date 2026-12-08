package com.kerneldroid.karchiver.data

import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.regex.PatternSyntaxException

enum class BatchRenameCaseMode {
    UNCHANGED,
    LOWER,
    UPPER,
    TITLE
}

enum class BatchRenameConflict {
    EMPTY,
    INVALID_CHARS,
    DUPLICATE_TARGET,
    ALREADY_EXISTS
}

data class BatchRenameConfig(
    val template: String = "",
    val find: String = "",
    val replace: String = "",
    val useRegex: Boolean = false,
    val caseSensitive: Boolean = true,
    val prefix: String = "",
    val suffix: String = "",
    val caseMode: BatchRenameCaseMode = BatchRenameCaseMode.UNCHANGED,
    val startIndex: Int = 1
)

data class BatchRenameItem(
    val file: File,
    val originalName: String,
    val newName: String,
    val conflict: BatchRenameConflict? = null
) {
    val hasChanged: Boolean get() = originalName != newName
}

data class BatchRenamePreview(
    val items: List<BatchRenameItem>,
    val regexError: String? = null
)

object BatchRenamer {

    private val INDEX_TOKEN_REGEX = Regex("""\{n(?::0*(\d+))?\}""")
    private val DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd", Locale.ROOT)
    private val INVALID_FILENAME_CHARS = setOf('/', '\\', '\u0000', ':', '*', '?', '"', '<', '>', '|')

    fun validateFindPattern(config: BatchRenameConfig): String? {
        if (!config.useRegex || config.find.isEmpty()) return null
        return try {
            compileFindRegex(config)
            null
        } catch (e: PatternSyntaxException) {
            e.description ?: e.message ?: "Invalid regular expression"
        }
    }

    fun preview(
        items: List<FileItem>,
        config: BatchRenameConfig,
        existingNames: Set<String> = emptySet(),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): List<BatchRenameItem> = previewWithValidation(items, config, existingNames, zoneId).items

    fun previewWithValidation(
        items: List<FileItem>,
        config: BatchRenameConfig,
        existingNames: Set<String> = emptySet(),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): BatchRenamePreview {
        var regexError: String? = null
        val compiledRegex: Regex? = if (config.useRegex && config.find.isNotEmpty()) {
            try {
                compileFindRegex(config)
            } catch (e: PatternSyntaxException) {
                regexError = e.description ?: e.message ?: "Invalid regular expression"
                null
            }
        } else {
            null
        }

        val rawTargets = items.mapIndexed { idx, item ->
            val indexNumber = config.startIndex + idx
            computeNewName(item, config, indexNumber, compiledRegex, zoneId) { err ->
                if (regexError == null) regexError = err
            }
        }

        val targetCounts = HashMap<String, Int>(rawTargets.size)
        for (name in rawTargets) {
            val trimmed = name.trim()
            if (trimmed.isNotEmpty() && !hasInvalidChars(trimmed)) {
                val key = trimmed.lowercase(Locale.ROOT)
                targetCounts[key] = (targetCounts[key] ?: 0) + 1
            }
        }

        val batchSourcesLower = items.mapTo(HashSet(items.size)) { it.name.lowercase(Locale.ROOT) }
        val existingLower = existingNames.mapTo(HashSet(existingNames.size)) { it.lowercase(Locale.ROOT) }

        val previewItems = items.mapIndexed { idx, item ->
            val candidate = rawTargets[idx]
            val conflict = detectConflict(
                originalName = item.name,
                newName = candidate,
                targetCounts = targetCounts,
                existingLower = existingLower,
                batchSourcesLower = batchSourcesLower
            )
            BatchRenameItem(
                file = item.file,
                originalName = item.name,
                newName = candidate,
                conflict = conflict
            )
        }

        return BatchRenamePreview(items = previewItems, regexError = regexError)
    }

    private fun compileFindRegex(config: BatchRenameConfig): Regex {
        val options = if (config.caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
        return Regex(config.find, options)
    }

    private fun computeNewName(
        item: FileItem,
        config: BatchRenameConfig,
        indexNumber: Int,
        compiledRegex: Regex?,
        zoneId: ZoneId,
        onRegexError: (String) -> Unit
    ): String {
        val (origBase, origExt) = splitNameAndExtension(item.name, item.isDirectory)
        val dateStr = Instant.ofEpochMilli(item.lastModified).atZone(zoneId).format(DATE_FORMATTER)

        val templateIncludesExt = config.template.isNotBlank() && config.template.contains("{ext}")
        var working = if (config.template.isNotBlank()) {
            expandTemplate(config.template, origBase, origExt, indexNumber, dateStr)
        } else {
            origBase
        }

        if (config.find.isNotEmpty()) {
            working = if (config.useRegex) {
                if (compiledRegex != null) {
                    try {
                        compiledRegex.replace(working, config.replace)
                    } catch (e: IllegalArgumentException) {
                        onRegexError(e.message ?: "Invalid replacement syntax")
                        working
                    } catch (e: IndexOutOfBoundsException) {
                        onRegexError(e.message ?: "Invalid replacement group reference")
                        working
                    }
                } else {
                    working
                }
            } else {
                working.replace(config.find, config.replace, ignoreCase = !config.caseSensitive)
            }
        }

        if (templateIncludesExt) {
            val (baseAfter, extAfter) = splitNameAndExtension(working, item.isDirectory)
            val decoratedBase = applyCaseMode(config.prefix + baseAfter + config.suffix, config.caseMode)
            return if (extAfter.isNotEmpty()) "$decoratedBase.$extAfter" else decoratedBase
        }

        val decoratedBase = applyCaseMode(config.prefix + working + config.suffix, config.caseMode)
        return if (origExt.isNotEmpty()) "$decoratedBase.$origExt" else decoratedBase
    }

    private fun expandTemplate(
        template: String,
        baseName: String,
        ext: String,
        indexNumber: Int,
        dateStr: String
    ): String {
        var out = template
            .replace("{name}", baseName)
            .replace("{date}", dateStr)

        out = if (ext.isEmpty()) {
            out.replace(".{ext}", "").replace("{ext}", "")
        } else {
            out.replace("{ext}", ext)
        }

        out = INDEX_TOKEN_REGEX.replace(out) { match ->
            val widthStr = match.groupValues[1]
            if (widthStr.isEmpty()) {
                indexNumber.toString()
            } else {
                val width = widthStr.toIntOrNull()?.coerceIn(1, 12) ?: 1
                indexNumber.toString().padStart(width, '0')
            }
        }
        return out
    }

    private fun splitNameAndExtension(name: String, isDirectory: Boolean): Pair<String, String> {
        if (isDirectory) return name to ""
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.length - 1) return name to ""
        return name.substring(0, dot) to name.substring(dot + 1)
    }

    private fun applyCaseMode(input: String, mode: BatchRenameCaseMode): String = when (mode) {
        BatchRenameCaseMode.UNCHANGED -> input
        BatchRenameCaseMode.LOWER -> input.lowercase(Locale.ROOT)
        BatchRenameCaseMode.UPPER -> input.uppercase(Locale.ROOT)
        BatchRenameCaseMode.TITLE -> toTitleCase(input)
    }

    private fun toTitleCase(input: String): String {
        if (input.isEmpty()) return input
        val sb = StringBuilder(input.length)
        var capitalizeNext = true
        for (ch in input) {
            if (ch.isLetterOrDigit()) {
                if (capitalizeNext) {
                    sb.append(ch.titlecaseChar())
                    capitalizeNext = false
                } else {
                    sb.append(ch.lowercaseChar())
                }
            } else {
                sb.append(ch)
                capitalizeNext = true
            }
        }
        return sb.toString()
    }

    private fun detectConflict(
        originalName: String,
        newName: String,
        targetCounts: Map<String, Int>,
        existingLower: Set<String>,
        batchSourcesLower: Set<String>
    ): BatchRenameConflict? {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return BatchRenameConflict.EMPTY
        if (hasInvalidChars(trimmed)) return BatchRenameConflict.INVALID_CHARS

        val targetLower = trimmed.lowercase(Locale.ROOT)
        if ((targetCounts[targetLower] ?: 0) > 1) return BatchRenameConflict.DUPLICATE_TARGET

        val originalLower = originalName.lowercase(Locale.ROOT)
        if (targetLower in existingLower && targetLower != originalLower && targetLower !in batchSourcesLower) {
            return BatchRenameConflict.ALREADY_EXISTS
        }
        return null
    }

    private fun hasInvalidChars(name: String): Boolean {
        if (name == "." || name == "..") return true
        return name.any { ch -> ch in INVALID_FILENAME_CHARS || ch.code < 0x20 }
    }
}
