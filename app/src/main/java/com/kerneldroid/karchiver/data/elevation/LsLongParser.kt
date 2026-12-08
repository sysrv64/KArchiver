package com.kerneldroid.karchiver.data.elevation

import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

private val LsLongLine = Regex("""^(\S+)\s+\d+\s+\S+\s+\S+\s+(\d+(?:,\s*\d+)?)\s+(.*)$""")

internal fun extractLsSymlinkNames(output: String): List<String> {
    val names = ArrayList<String>()
    for (raw in output.split('\n')) {
        val line = raw.trimEnd('\r')
        if (line.isBlank() || line.startsWith("total")) continue
        val match = LsLongLine.matchEntire(line) ?: continue
        val perms = match.groupValues[1]
        if (perms.firstOrNull() != 'l') continue
        val parsed = splitDateAndName(match.groupValues[3]) ?: continue
        var name = parsed.third
        val arrow = name.indexOf(" -> ")
        if (arrow >= 0) name = name.substring(0, arrow)
        if (name.isEmpty() || name == "." || name == "..") continue
        names.add(name)
    }
    return names
}

internal fun parseLsLong(
    dir: File,
    output: String,
    now: Long = System.currentTimeMillis(),
    symlinkDirs: Set<String> = emptySet()
): List<ElevatedEntry> {
    val result = ArrayList<ElevatedEntry>()
    for (raw in output.split('\n')) {
        val line = raw.trimEnd('\r')
        if (line.isBlank()) continue
        if (line.startsWith("total")) continue
        val match = LsLongLine.matchEntire(line) ?: continue
        val perms = match.groupValues[1]
        val type = perms.firstOrNull() ?: continue
        if (type !in "dl-cpsb?-") continue
        val rawSize = match.groupValues[2]
        val size = if (type == 'c' || type == 'b' || rawSize.contains(',')) {
            0L
        } else {
            rawSize.toLongOrNull() ?: 0L
        }
        val parsed = splitDateAndName(match.groupValues[3]) ?: continue
        var name = parsed.third
        if (type == 'l') {
            val arrow = name.indexOf(" -> ")
            if (arrow >= 0) name = name.substring(0, arrow)
        }
        if (name.isEmpty() || name == "." || name == "..") continue
        val isDir = type == 'd' || (type == 'l' && name in symlinkDirs)
        result.add(
            ElevatedEntry(
                file = File(dir, name),
                isDirectory = isDir,
                size = if (isDir) 0L else size,
                modified = parseLsDate(parsed.first, parsed.second, now),
                mode = permissionsToMode(perms)
            )
        )
    }
    return result
}

private fun splitDateAndName(rest: String): Triple<String, String, String>? {
    val text = rest.trimStart()
    if (text.isEmpty()) return null
    if (text.length >= 10 && text[4] == '-' && text[7] == '-') {
        val date = text.substring(0, 10)
        val after = text.substring(10).trimStart()
        val time = after.substringBefore(' ')
        val name = after.substringAfter(' ', "")
        return Triple(date, time, name)
    }
    val first = text.substringBefore(' ')
    val rem1 = text.substringAfter(' ', "").trimStart()
    if (rem1.isEmpty()) return null
    val second = rem1.substringBefore(' ')
    val rem2 = rem1.substringAfter(' ', "").trimStart()
    if (rem2.isEmpty()) return null
    val third = rem2.substringBefore(' ')
    val name = rem2.substringAfter(' ', "")
    return Triple("$first $second", third, name)
}

internal fun permissionsToMode(perms: String): Int {
    val p = perms.take(10)
    var mode = 0
    for (i in 0 until 9) {
        val c = p.getOrNull(i + 1) ?: continue
        val set = when (c) {
            'r', 'w', 'x', 's', 't' -> true
            else -> false
        }
        if (set) mode = mode or (1 shl (8 - i))
    }
    if (p.getOrNull(3) == 's' || p.getOrNull(3) == 'S') mode = mode or 0x800
    if (p.getOrNull(6) == 's' || p.getOrNull(6) == 'S') mode = mode or 0x400
    if (p.getOrNull(9) == 't' || p.getOrNull(9) == 'T') mode = mode or 0x200
    return mode
}

private fun parseLsDate(date: String, time: String, now: Long): Long {
    return try {
        if (date.contains('-')) {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).parse("$date $time")?.time ?: 0L
        } else if (time.length == 4 && time.all { it.isDigit() }) {
            SimpleDateFormat("MMM d yyyy", Locale.US).parse("$date $time")?.time ?: 0L
        } else {
            val reference = Calendar.getInstance().apply { timeInMillis = now }
            val refYear = reference.get(Calendar.YEAR)
            val fmt = SimpleDateFormat("yyyy MMM d HH:mm", Locale.US).apply { isLenient = false }
            val currentYearParsed = runCatching { fmt.parse("$refYear $date $time") }.getOrNull()
            if (currentYearParsed != null && currentYearParsed.time <= now) {
                return currentYearParsed.time
            }
            for (delta in 1..4) {
                val candidate = runCatching { fmt.parse("${refYear - delta} $date $time") }.getOrNull()
                if (candidate != null) return candidate.time
            }
            currentYearParsed?.time ?: 0L
        }
    } catch (_: Exception) {
        0L
    }
}
