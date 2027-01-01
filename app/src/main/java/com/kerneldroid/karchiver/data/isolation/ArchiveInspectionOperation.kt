package com.kerneldroid.karchiver.data.isolation

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/** One descriptor set, one archive operation, one bounded response. */
internal class ArchiveInspectionOperation private constructor(
    val kind: Kind,
    val argument: String,
    val maxBytes: Long
) {
    enum class Kind(val code: Int) {
        CATALOG(0),
        READ_ENTRY(1),
        VERIFY(2),
        SIFT(3),
        EXTRACT(4),
        EDIT(5)
    }

    val transaction get() = kind == Kind.EXTRACT || kind == Kind.EDIT
    val longRunning get() = transaction || kind == Kind.VERIFY
    val timeoutMs get() = if (longRunning) ArchiveInspectionPolicy.TRANSACTION_TIMEOUT_MS else ArchiveInspectionPolicy.TIMEOUT_MS

    /** Only READ_ENTRY carries an archive-internal member identifier. */
    val entryName: String get() = if (kind == Kind.READ_ENTRY) argument else ""
    val siftRequest: String get() = if (kind == Kind.SIFT) argument else ""

    /**
     * SharedMemory is a per-operation bound, not a universal fixed mapping.
     * Even a zero-byte member needs a nonempty native direct output buffer.
     * Keep the existing catalog/verify request envelope compatible while
     * applying the tighter actual output size at both ends of the IPC.
     */
    val mappingCapacity: Int get() = when (kind) {
        Kind.EDIT -> 256
        Kind.CATALOG, Kind.EXTRACT -> ArchiveInspectionPolicy.MAX_RESULT_BYTES
        Kind.READ_ENTRY -> maxBytes.toInt().coerceAtLeast(1)
        Kind.VERIFY -> MAX_VERIFY_REPORT_BYTES
        Kind.SIFT -> MAX_SIFT_REPORT_BYTES
    }

    val nativeResultLimit: Long get() = if (transaction) maxBytes else minOf(maxBytes, mappingCapacity.toLong())

    fun acceptsPasswordBytes(length: Int): Boolean =
        length in 0..ArchiveInspectionPolicy.MAX_PASSWORD_BYTES && (kind != Kind.SIFT || length == 0)

    fun acceptsLength(length: Int): Boolean = when (kind) {
        Kind.EDIT -> length in 8..mappingCapacity
        Kind.CATALOG, Kind.EXTRACT -> length in ArchiveInspectionWire.HEADER_BYTES..ArchiveInspectionPolicy.MAX_RESULT_BYTES
        Kind.READ_ENTRY -> length >= 0 && length.toLong() <= maxBytes
        Kind.VERIFY -> length in 1..MAX_VERIFY_REPORT_BYTES
        Kind.SIFT -> length in 1..MAX_SIFT_REPORT_BYTES
    }

    // Empty member data is represented by a successful zero-length result, not an error.
    // Positive lengths always carry SharedMemory, while zero and negative results never do.
    fun acceptsResponse(length: Int, hasMemory: Boolean): Boolean =
        if (length < 0) !hasMemory && ArchiveInspectionStatus.fromCode(length) != null
        else acceptsLength(length) && (hasMemory == (length > 0))

    companion object {
        const val MAX_VERIFY_REPORT_BYTES = 1024 * 1024
        // A conservative Binder UTF-16 envelope even for a maximally escaped
        // ordinary candidate list; the Rust search parser checks it again.
        const val MAX_SIFT_REQUEST_BYTES = 256 * 1024
        const val MAX_SIFT_REPORT_BYTES = 16 * 1024 * 1024

        fun catalog() = ArchiveInspectionOperation(Kind.CATALOG, "", ArchiveInspectionPolicy.MAX_RESULT_BYTES.toLong())

        fun verify() = ArchiveInspectionOperation(Kind.VERIFY, "", ArchiveInspectionPolicy.MAX_RESULT_BYTES.toLong())

        /** Sift accepts query JSON only, never a destination path or password. */
        fun sift(request: String): ArchiveInspectionOperation {
            if (request.isEmpty() || '\u0000' in request) {
                throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
            }
            if (request.length > MAX_SIFT_REQUEST_BYTES) {
                throw IsolatedInspectionException(ArchiveInspectionStatus.LIMIT)
            }
            val bytes = try {
                Charsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(request)).remaining()
            } catch (_: java.nio.charset.CharacterCodingException) {
                throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
            }
            if (bytes > MAX_SIFT_REQUEST_BYTES) {
                throw IsolatedInspectionException(ArchiveInspectionStatus.LIMIT)
            }
            return ArchiveInspectionOperation(Kind.SIFT, request, MAX_SIFT_REPORT_BYTES.toLong())
        }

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

        fun fromRequest(operation: Int, argument: String?, maxBytes: Long): ArchiveInspectionOperation {
            val kind = Kind.entries.firstOrNull { it.code == operation }
                ?: throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
            val name = argument ?: throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
            if (kind == Kind.EXTRACT || kind == Kind.EDIT) {
                if (maxBytes !in 1L..(1L shl 40) || name.isEmpty() || !acceptsEntryName(name)) {
                    throw IsolatedInspectionException(ArchiveInspectionStatus.LIMIT)
                }
                return ArchiveInspectionOperation(kind, name, maxBytes)
            }
            if (kind == Kind.READ_ENTRY) return read(name, maxBytes)
            if (kind == Kind.SIFT) {
                if (maxBytes != MAX_SIFT_REPORT_BYTES.toLong()) {
                    throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
                }
                return sift(name)
            }
            if (name.isNotEmpty() || maxBytes != ArchiveInspectionPolicy.MAX_RESULT_BYTES.toLong()) {
                throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
            }
            return when (kind) {
                Kind.CATALOG -> catalog()
                else -> verify()
            }
        }

        fun decodeVerification(snapshot: ByteArray): String {
            if (!verify().acceptsLength(snapshot.size)) {
                throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
            }
            return decodeUtf8(snapshot)
        }

        fun decodeSift(snapshot: ByteArray): String {
            if (snapshot.size !in 1..MAX_SIFT_REPORT_BYTES) {
                throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
            }
            return decodeUtf8(snapshot)
        }

        private fun decodeUtf8(snapshot: ByteArray): String {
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
