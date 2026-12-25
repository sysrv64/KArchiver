package com.kerneldroid.karchiver.presentation.browser

internal fun addEntryBytes(total: Long, bytes: Long): Long =
    total + bytes.coerceIn(0L, Long.MAX_VALUE - total)

// Only siblings can be selected together. Directory rows already include descendants.
internal class ArchiveSelection(rows: Map<String, ExplorerRow>, selected: Set<String>) {
    private val entries = selected.mapNotNull(rows::get)
    val valid = entries.isNotEmpty() && entries.size == selected.size
    val single = entries.singleOrNull()?.takeIf { valid }
    val folders = entries.count { it.isDir }
    val files = entries.size - folders
    val canShare = valid && folders == 0
    val canOpenWith = single?.isDir == false
    val bytes = entries.fold(0L) { total, row -> addEntryBytes(total, row.size) }

    fun clipboardText(quote: Boolean): String =
        entries.joinToString(if (quote) " " else "\n") { formatClipboardPath(it.path, quote) }
}
