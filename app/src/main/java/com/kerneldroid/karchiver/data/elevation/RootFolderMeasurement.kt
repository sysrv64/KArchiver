package com.kerneldroid.karchiver.data.elevation

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.Base64

/** No recursive privileged command: each directory is separately admitted by the caller's
 * scope policy. Batch lstat calls; don't parse human-readable ls dates, sizes or link arrows.
 * The shell transport is line-oriented, so never send raw names through it. */
internal fun rootFolderMeasurementCommand(dir: File): String? {
    if (!dir.isAbsolute || dir.path.split('/').any { it == "." || it == ".." } || '\u0000' in dir.path) return null
    val quoted = "'" + dir.path.replace("'", "'\\''") + "'"
    return """
        export LC_ALL=C
        cd -P $quoted && [ "$(pwd -P)" = $quoted ] || exit 1
        { find . -mindepth 1 -maxdepth 1 -exec sh -c '
            printf "%s\0" "$@"; printf "\0"
            stat -c "%f %s" -- "$@" || exit 1
            printf "\0"
        ' sh {} + && printf END; } | base64
    """.trimIndent()
}

internal fun decodeRootFolderMeasurement(
    dir: File, encoded: String, maxEntries: Int = MAX_MEASUREMENT_CHILDREN
): List<ElevatedEntry>? {
    val data = try {
        val compact = encoded.filterNot { it == '\r' || it == '\n' }
        val bytes = Base64.getDecoder().decode(compact)
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: IllegalArgumentException) {
        return null
    } catch (_: CharacterCodingException) {
        return null
    }
    // Names and one numeric stat line per name for each find -exec batch; only a complete
    // walk appends END. A failed/partial stat or truncated transport is not an empty folder.
    val entries = ArrayList<ElevatedEntry>()
    var at = 0
    while (at < data.length) {
        if (data.length - at == 3 && data.startsWith("END", at)) return entries
        val names = ArrayList<String>()
        while (true) {
            val end = data.indexOf('\u0000', at)
            if (end < 0) return null
            val path = data.substring(at, end)
            at = end + 1
            if (path.isEmpty()) break
            if (!path.startsWith("./")) return null
            val name = path.substring(2)
            if (name.isEmpty() || name == "." || name == ".." || '/' in name) return null
            if (names.size >= maxEntries - entries.size) return null
            names += name
        }
        if (names.isEmpty()) return null
        for (name in names) {
            val end = data.indexOf('\n', at)
            if (end < 0) return null
            val fields = data.substring(at, end).split(' ')
            if (fields.size != 2) return null
            val mode = fields[0].toIntOrNull(16)?.takeIf { it in 0..0xffff } ?: return null
            val size = fields[1].toLongOrNull()?.takeIf { it >= 0 } ?: return null
            val type = mode and 0xf000
            entries += ElevatedEntry(File(dir, name), type == 0x4000,
                if (type == 0x8000) size else 0L, 0, mode and 0xfff, symbolicLink = type == 0xa000)
            at = end + 1
        }
        if (data.getOrNull(at++) != '\u0000') return null
    }
    return null
}
