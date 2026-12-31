package com.kerneldroid.karchiver.data.isolation

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/** One descriptor, one archive operation, one bounded response. */
internal class ArchiveInspectionOperation private constructor(
    val kind: Kind,
    val entryName: String,
    val maxBytes: Long
) {
    enum class Kind(val code: Int) {
        CATALOG(0),
        READ_ENTRY(1),
        VERIFY(2)
    }

    fun acceptsLength(length: Int): Boolean = when (kind) {
        Kind.CATALOG -> length in ArchiveInspectionWire.HEADER_BYTES..ArchiveInspectionPolicy.MAX_RESULT_BYTES
        Kind.READ_ENTRY -> length >= 0 && length.toLong() <= maxBytes
        Kind.VERIFY -> length in 1..MAX_VERIFY_REPORT_BYTES
    }

    // Empty member data is represented by a successful zero-length result, not an error.
    // Positive lengths always carry SharedMemory, while zero and negative results never do.
    fun acceptsResponse(length: Int, hasMemory: Boolean): Boolean =
        if (length < 0) !hasMemory && ArchiveInspectionStatus.fromCode(length) != null
        else acceptsLength(length) && (hasMemory == (length > 0))

    companion object {
        const val MAX_VERIFY_REPORT_BYTES = 1024 * 1024

        fun catalog() = ArchiveInspectionOperation(Kind.CATALOG, "", ArchiveInspectionPolicy.MAX_RESULT_BYTES.toLong())

        fun verify() = ArchiveInspectionOperation(Kind.VERIFY, "", ArchiveInspectionPolicy.MAX_RESULT_BYTES.toLong())

        fun read(entryName: String, maxBytes: Long): ArchiveInspectionOperation {
            if (!acceptsEntryName(entryName)) {
                throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
            }
            if (maxBytes !in 0L..ArchiveInspectionPolicy.MAX_RESULT_BYTES.toLong()) {
                throw IsolatedInspectionException(ArchiveInspectionStatus.LIMIT)
            }
            return ArchiveInspectionOperation(Kind.READ_ENTRY, entryName, maxBytes)
        }

        // Archive-internal identifier only; not a filesystem destination or a path to open.
        private fun acceptsEntryName(name: String): Boolean {
            if (name.isEmpty() || name.length > ArchiveInspectionPolicy.MAX_NAME_BYTES || '\u0000' in name) {
                return false
            }
            return try {
                Charsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(name)).remaining() <= ArchiveInspectionPolicy.MAX_NAME_BYTES
            } catch (_: java.nio.charset.CharacterCodingException) {
                false
            }
        }

        fun fromRequest(operation: Int, entryName: String?, maxBytes: Long): ArchiveInspectionOperation {
            val kind = Kind.entries.firstOrNull { it.code == operation }
                ?: throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
            val name = entryName ?: throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
            if (kind == Kind.READ_ENTRY) return read(name, maxBytes)
            if (name.isNotEmpty() || maxBytes != ArchiveInspectionPolicy.MAX_RESULT_BYTES.toLong()) {
                throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
            }
            return if (kind == Kind.CATALOG) catalog() else verify()
        }

        fun decodeVerification(snapshot: ByteArray): String {
            if (!verify().acceptsLength(snapshot.size)) {
                throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
            }
            return try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(snapshot)).toString()
            } catch (_: java.nio.charset.CharacterCodingException) {
                throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
            }
        }
    }
}
