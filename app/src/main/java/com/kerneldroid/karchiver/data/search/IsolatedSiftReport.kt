package com.kerneldroid.karchiver.data.search

import com.kerneldroid.karchiver.data.PreviewJsonScanner
import com.kerneldroid.karchiver.data.isolation.ArchiveInspectionPolicy
import com.kerneldroid.karchiver.data.isolation.ArchiveInspectionStatus
import com.kerneldroid.karchiver.data.isolation.IsolatedInspectionException
import kotlinx.coroutines.CancellationException

/**
 * The worker's search results are advisory. Parse the native flat schema without
 * a general-purpose DOM, reject missing/duplicate fields, and bound allocations
 * before adding an entry. Queries are never reconstructed from worker output.
 */
internal fun parseIsolatedSiftReport(
    json: String, terms: Int, includeIndex: Boolean, totalBytes: Long,
    hideHidden: Boolean = false, checkActive: () -> Unit = {}
): SiftResponse {
    try {
        require(json.length in 1..ArchiveInspectionPolicy.MAX_RESULT_BYTES)
        require(terms in 0..16 && totalBytes in 0..(64L * 1024 * 1024))
        val reader = PreviewJsonScanner(json, strictStrings = true)
        val entries = ArrayList<SiftMember>()
        val hits = ArrayList<SiftHit>()
        val found = HashSet<Int>()
        val counts = HashMap<String, Int>()
        var namesBytes = 0
        var format: String? = null
        var truncated: Boolean? = null
        var unsupported: Boolean? = null
        var scannedBytes: Long? = null

        fun name(): String {
            val value = reader.readString(MAX_NAME_BYTES)
            require(value.isNotEmpty() && '\u0000' !in value)
            require(value.split('/', '\\').none {
                it == ".karchiver-trash" || it == ".." ||
                    (hideHidden && it != "." && it.startsWith('.'))
            })
            require(validUtf16(value) && value.toByteArray(Charsets.UTF_8).size <= MAX_NAME_BYTES)
            return value
        }

        fun entry(): SiftMember {
            var path: String? = null
            var size: Long? = null
            var modified: Long? = null
            var directory: Boolean? = null
            reader.exactObject(4) { field ->
                when (field) {
                    "name" -> path = name()
                    "size" -> size = reader.readNullableNonNegativeLong()
                    "mtimeMs" -> modified = reader.readNullableNonNegativeLong()
                    "isDirectory" -> directory = reader.readRequiredBoolean()
                    else -> error("Unknown entry field")
                }
            }
            val member = requireNotNull(path)
            namesBytes += member.toByteArray(Charsets.UTF_8).size
            require(namesBytes <= MAX_INDEX_NAME_BYTES)
            return SiftMember(member, size, modified, requireNotNull(directory))
        }

        fun hit(): SiftHit {
            var term: Int? = null
            var path: String? = null
            var line: Int? = null
            var snippet: String? = null
            reader.exactObject(4) { field ->
                when (field) {
                    "term" -> term = reader.readRequiredNonNegativeLong().also {
                        require(it < terms && found.add(it.toInt()))
                    }.toInt()
                    "name" -> path = name()
                    "line" -> line = reader.readRequiredNonNegativeLong().also { require(it <= Int.MAX_VALUE) }.toInt()
                    "snippet" -> snippet = reader.readString(1024).also { require(validUtf16(it)) }
                    else -> error("Unknown hit field")
                }
            }
            return SiftHit(requireNotNull(term), requireNotNull(path), requireNotNull(line), requireNotNull(snippet))
        }

        reader.exactObject(10) { field ->
            checkActive()
            when (field) {
                "format" -> format = reader.readString(16).also { require(it in SIFT_FORMATS) }
                "entries" -> reader.boundedArray(if (includeIndex) ArchiveInspectionPolicy.MAX_SIFT_ENTRIES else 0) {
                    checkActive()
                    entries.add(entry())
                }
                "matches" -> reader.boundedArray(terms) {
                    checkActive()
                    hits.add(hit())
                }
                "skippedEncrypted", "skippedLimit", "skippedBinary", "skippedCorrupt" ->
                    counts[field] = reader.readRequiredNonNegativeLong().also { require(it <= 65_536) }.toInt()
                "truncated" -> truncated = reader.readRequiredBoolean()
                "unsupported" -> unsupported = reader.readRequiredBoolean()
                "scannedBytes" -> scannedBytes = reader.readRequiredNonNegativeLong().also {
                    // One bounded EOF lookahead can consume a byte beyond the requested budget.
                    require(it <= totalBytes + 1)
                }
                else -> error("Unknown Sift report field")
            }
        }
        reader.requireEnd()
        requireNotNull(scannedBytes)
        val partial = requireNotNull(truncated)
        val unavailable = requireNotNull(unsupported)
        val limited = maxOf(requireNotNull(counts["skippedLimit"]),
            if (partial || unavailable || requireNotNull(counts["skippedCorrupt"]) > 0) 1 else 0)
        return SiftResponse(
            SiftIndex(requireNotNull(format), entries, requireNotNull(counts["skippedEncrypted"])),
            hits, partial, limited, unavailable
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
    }
}

private const val MAX_NAME_BYTES = 4096
private const val MAX_INDEX_NAME_BYTES = 1024 * 1024
private val SIFT_FORMATS = setOf(
    "zip", "7z", "rar", "tar", "tar.gz", "tar.bz2", "tar.xz", "tar.zst",
    "tar.lz4", "gz", "bz2", "xz", "zst", "lz4"
)

private fun PreviewJsonScanner.exactObject(fields: Int, value: (String) -> Unit) {
    expect('{')
    val seen = HashSet<String>(fields)
    repeat(fields) { index ->
        val field = readString(32)
        require(seen.add(field))
        expect(':')
        value(field)
        if (index < fields - 1) expect(',')
    }
    expect('}')
}

private fun PreviewJsonScanner.boundedArray(max: Int, element: () -> Unit) {
    expect('[')
    if (consumeIf(']')) return
    var count = 0
    while (true) {
        require(count++ < max)
        element()
        if (consumeIf(']')) return
        expect(',')
    }
}

private fun validUtf16(value: String): Boolean {
    var i = 0
    while (i < value.length) {
        val c = value[i++]
        if (c.isHighSurrogate()) {
            if (i >= value.length || !value[i++].isLowSurrogate()) return false
        } else if (c.isLowSurrogate()) return false
    }
    return true
}
