package com.kerneldroid.karchiver.data.trash

import com.kerneldroid.karchiver.data.canonicalPathSafe
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID

internal const val TRASH_META_FILE_NAME = ".karchiver-trash-meta.json"
private const val NOMEDIA_FILE_NAME = ".nomedia"

internal data class TrashSidecarMeta(
    val id: String,
    val originalPath: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val deletedAt: Long
)

internal data class DiskTrashScanResult(
    val recovered: List<TrashEntry>,
    val staleEntryDirs: List<File>
)

internal fun writeTrashMetadata(entryDir: File, entry: TrashEntry): Boolean {
    val file = File(entryDir, TRASH_META_FILE_NAME)
    val payload = buildString(256) {
        append('{')
        append("\"v\":1,")
        append("\"id\":\"").append(escapeJson(entry.id)).append("\",")
        append("\"originalPath\":\"").append(escapeJson(entry.originalPath)).append("\",")
        append("\"name\":\"").append(escapeJson(entry.name)).append("\",")
        append("\"isDirectory\":").append(entry.isDirectory).append(',')
        append("\"size\":").append(entry.size).append(',')
        append("\"deletedAt\":").append(entry.deletedAt)
        append('}')
    }
    return runCatching {
        file.writeText(payload, StandardCharsets.UTF_8)
        true
    }.getOrDefault(false)
}

internal fun readTrashMetadata(entryDir: File): TrashSidecarMeta? {
    val file = File(entryDir, TRASH_META_FILE_NAME)
    if (!file.isFile || file.length() > 64 * 1024) return null
    val raw = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return null
    val id = extractJsonString(raw, "id")?.takeIf { it.isNotBlank() } ?: return null
    val originalPath = extractJsonString(raw, "originalPath")?.takeIf { it.startsWith("/") } ?: return null
    val name = extractJsonString(raw, "name")?.takeIf { it.isNotBlank() } ?: return null
    val isDirectory = extractJsonBoolean(raw, "isDirectory") ?: return null
    val size = extractJsonLong(raw, "size") ?: 0L
    val deletedAt = extractJsonLong(raw, "deletedAt") ?: 0L
    return TrashSidecarMeta(
        id = id,
        originalPath = originalPath,
        name = name,
        isDirectory = isDirectory,
        size = size.coerceAtLeast(0L),
        deletedAt = deletedAt.coerceAtLeast(0L)
    )
}

internal fun scanDiskTrashEntries(
    trashRoots: List<Pair<File, File>>,
    existingIds: Set<String>,
    existingStoredPaths: Set<String>,
    nowMillis: Long = System.currentTimeMillis()
): DiskTrashScanResult {
    val knownIds = existingIds.toHashSet()
    val knownPaths = HashSet<String>(existingStoredPaths.size * 2)
    for (p in existingStoredPaths) {
        knownPaths.add(p)
        knownPaths.add(canonicalPathSafe(File(p)))
    }
    val seenRoots = HashSet<String>()
    val recovered = ArrayList<TrashEntry>()
    val staleDirs = ArrayList<File>()

    for ((volumeRoot, trashRoot) in trashRoots) {
        val canonicalRoot = canonicalPathSafe(trashRoot)
        if (!seenRoots.add(canonicalRoot)) continue
        if (!trashRoot.isDirectory || isSymlinkNoFollow(trashRoot)) continue
        val topChildren = trashRoot.listFiles() ?: continue
        for (child in topChildren) {
            val childName = child.name
            if (childName == NOMEDIA_FILE_NAME || childName == TRASH_META_FILE_NAME) continue
            val childIsLink = isSymlinkNoFollow(child)
            if (!childIsLink && child.isDirectory) {
                val meta = readTrashMetadata(child)
                val innerChildren = child.listFiles()?.filter { it.name != TRASH_META_FILE_NAME }.orEmpty()
                if (innerChildren.isEmpty()) {
                    // Only flag empty entry dirs that aren't referenced by an existing DB row.
                    if (childName !in knownIds) {
                        staleDirs.add(child)
                    }
                    continue
                }
                for (payload in innerChildren) {
                    val abs = payload.absolutePath
                    val canon = canonicalPathSafe(payload)
                    if (abs in knownPaths || canon in knownPaths) continue
                    val payloadIsLink = isSymlinkNoFollow(payload)
                    val isDir = !payloadIsLink && payload.isDirectory
                    val size = if (isDir || payloadIsLink) 0L else payload.length().coerceAtLeast(0L)
                    val useMeta = meta != null && (meta.name == payload.name || innerChildren.size == 1)
                    val candidateId = when {
                        useMeta && meta.id !in knownIds -> meta.id
                        innerChildren.size == 1 && childName !in knownIds -> childName
                        else -> deterministicTrashId(canon)
                    }
                    val id = if (candidateId in knownIds) deterministicTrashId("$canon#$candidateId") else candidateId
                    val originalPath = if (useMeta) meta.originalPath else File(volumeRoot, payload.name).absolutePath
                    val deletedAt = when {
                        useMeta && meta.deletedAt > 0L -> meta.deletedAt
                        payload.lastModified() > 0L -> payload.lastModified()
                        child.lastModified() > 0L -> child.lastModified()
                        else -> nowMillis
                    }
                    knownIds.add(id)
                    knownPaths.add(abs)
                    knownPaths.add(canon)
                    recovered.add(
                        TrashEntry(
                            id = id,
                            originalPath = originalPath,
                            storedPath = abs,
                            name = payload.name,
                            isDirectory = isDir,
                            size = size,
                            deletedAt = deletedAt
                        )
                    )
                }
            } else {
                // Loose file or symlink directly inside `.karchiver-trash/`.
                val abs = child.absolutePath
                val canon = canonicalPathSafe(child)
                if (abs in knownPaths || canon in knownPaths) continue
                val id = deterministicTrashId(canon)
                if (id in knownIds) continue
                val size = if (childIsLink) 0L else child.length().coerceAtLeast(0L)
                val deletedAt = child.lastModified().takeIf { it > 0L } ?: nowMillis
                knownIds.add(id)
                knownPaths.add(abs)
                knownPaths.add(canon)
                recovered.add(
                    TrashEntry(
                        id = id,
                        originalPath = File(volumeRoot, childName).absolutePath,
                        storedPath = abs,
                        name = childName,
                        isDirectory = false,
                        size = size,
                        deletedAt = deletedAt
                    )
                )
            }
        }
    }
    return DiskTrashScanResult(recovered = recovered, staleEntryDirs = staleDirs)
}

private fun deterministicTrashId(key: String): String =
    UUID.nameUUIDFromBytes(key.toByteArray(StandardCharsets.UTF_8)).toString()

private fun isSymlinkNoFollow(file: File): Boolean =
    runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)

internal fun existsNoFollowSafe(file: File): Boolean =
    runCatching { Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS) }.getOrElse { file.exists() }

private fun escapeJson(value: String): String = buildString(value.length + 8) {
    for (ch in value) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch.code < 0x20) {
                append("\\u")
                append(ch.code.toString(16).padStart(4, '0'))
            } else {
                append(ch)
            }
        }
    }
}

private fun findJsonValueStart(json: String, key: String): Int {
    val needle = "\"$key\""
    var idx = json.indexOf(needle)
    while (idx >= 0) {
        var pos = idx + needle.length
        while (pos < json.length && json[pos].isWhitespace()) pos++
        if (pos < json.length && json[pos] == ':') {
            pos++
            while (pos < json.length && json[pos].isWhitespace()) pos++
            return pos
        }
        idx = json.indexOf(needle, idx + needle.length)
    }
    return -1
}

private fun extractJsonString(json: String, key: String): String? {
    var pos = findJsonValueStart(json, key)
    if (pos < 0 || pos >= json.length || json[pos] != '"') return null
    pos++
    val out = StringBuilder()
    while (pos < json.length) {
        val ch = json[pos++]
        if (ch == '"') return out.toString()
        if (ch == '\\') {
            if (pos >= json.length) return null
            when (val esc = json[pos++]) {
                '"' -> out.append('"')
                '\\' -> out.append('\\')
                '/' -> out.append('/')
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                't' -> out.append('\t')
                'b' -> out.append('\b')
                'f' -> out.append('\u000C')
                'u' -> {
                    if (pos + 4 > json.length) return null
                    val code = json.substring(pos, pos + 4).toIntOrNull(16) ?: return null
                    out.append(code.toChar())
                    pos += 4
                }
                else -> out.append(esc)
            }
        } else {
            out.append(ch)
        }
    }
    return null
}

private fun extractJsonBoolean(json: String, key: String): Boolean? {
    val pos = findJsonValueStart(json, key)
    if (pos < 0) return null
    return when {
        json.startsWith("true", pos) -> true
        json.startsWith("false", pos) -> false
        else -> null
    }
}

private fun extractJsonLong(json: String, key: String): Long? {
    var pos = findJsonValueStart(json, key)
    if (pos < 0 || pos >= json.length) return null
    val start = pos
    if (json[pos] == '-') pos++
    while (pos < json.length && json[pos].isDigit()) pos++
    if (pos == start) return null
    return json.substring(start, pos).toLongOrNull()
}
