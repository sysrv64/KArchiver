package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import java.io.File
import java.math.BigInteger
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/** Optional regular-file metadata. Never relax payload verification for timestamps. */
internal object MoltFileTimes {
    private const val MIN_MILLIS = -62_135_596_800_000L // year 1
    private const val MAX_MILLIS = 253_402_300_799_999L // year 9999

    data class ZipTimeHint(
        val declared: Boolean = false, val millis: Long? = null,
        val unsignedMillis: Long? = null
    )

    private fun bounded(millis: Long): Long? = millis.takeIf { it in MIN_MILLIS..MAX_MILLIS }

    private fun secondsToMillis(seconds: Long): Long? = try {
        bounded(Math.multiplyExact(seconds, 1000L))
    } catch (_: ArithmeticException) {
        null
    }

    /** Info-ZIP UT extra field: the first optional timestamp is signed UTC seconds.
     * The central version can set access/creation flags while storing only mtime. */
    fun zipExtendedTime(bytes: ByteArray, start: Int, length: Int): ZipTimeHint {
        if (length < 1 || start < 0 || start > bytes.size - length) return ZipTimeHint(declared = true)
        val flags = bytes[start].toInt() and 255
        if (flags and 7 != flags) return ZipTimeHint(declared = true)
        if (flags and 1 == 0) return ZipTimeHint()
        if (length < 5) return ZipTimeHint(declared = true)
        var seconds = 0
        for (i in 0..3) seconds = seconds or ((bytes[start + 1 + i].toInt() and 255) shl (8 * i))
        return ZipTimeHint(
            declared = true, millis = secondsToMillis(seconds.toLong()),
            unsignedMillis = if (seconds < 0) secondsToMillis(seconds.toLong() and 0xffff_ffffL) else null
        )
    }

    fun zipModifiedMillis(
        central: ZipTimeHint, local: ZipTimeHint, date: Int, time: Int, zone: ZoneId?
    ): Long? {
        // Do not replace a malformed or inconsistent explicit timestamp with
        // an apparently authoritative DOS date. It is only an optional attribute.
        if ((central.declared && central.millis == null) || (local.declared && local.millis == null)) return null
        if (central.millis != null && local.millis != null && central.millis != local.millis) return null
        val hint = if (central.millis != null) central else local
        // Some real Info-ZIP writers encode 2038–2106 as unsigned seconds
        // in the same 32-bit UT field. Never turn such a date into a time
        // before 1970. The DOS wall date disambiguates, allowing zone and
        // two-second DOS precision differences. A pre-1980 signed instant
        // is represented by the DOS minimum; otherwise ambiguous hints
        // are omitted rather than guessed.
        hint.unsignedMillis?.let { future ->
            val wall = zipDosWall(date, time) ?: return null
            if (wall == LocalDateTime.of(1980, 1, 1, 0, 0)) return hint.millis
            val utcWall = wall.toInstant(ZoneOffset.UTC).toEpochMilli()
            return if (kotlin.math.abs(utcWall - future) <= 172_800_000L) future else null
        }
        return hint.millis ?: zone?.let { zipDosMillis(date, time, it) }
    }

    /** ZIP DOS date/time has no zone. Use the device's local wall-clock zone,
     * but leave nonexistent/ambiguous clock-transition times unspecified. */
    private fun zipDosWall(date: Int, time: Int): LocalDateTime? = try {
        LocalDateTime.of(
            1980 + ((date ushr 9) and 127), (date ushr 5) and 15, date and 31,
            (time ushr 11) and 31, (time ushr 5) and 63, (time and 31) * 2
        )
    } catch (_: DateTimeException) {
        null
    }

    fun zipDosMillis(date: Int, time: Int, zone: ZoneId): Long? {
        val wall = zipDosWall(date, time) ?: return null
        return try {
            val offset = zone.rules.getValidOffsets(wall).singleOrNull()
            if (offset == null) null else bounded(wall.toInstant(offset).toEpochMilli())
        } catch (_: DateTimeException) {
            null
        } catch (_: ArithmeticException) {
            null
        }
    }

    /** TAR mtime is a bounded octal number or GNU signed base-256 field. */
    fun tarHeaderMillis(header: ByteArray): Long? {
        if (header.size < 148) return null
        val raw = header.copyOfRange(136, 148)
        val flags = raw[0].toInt() and 255
        if (flags and 0x80 != 0) {
            // Remove the encoding marker, sign-extending the remaining bits.
            if (flags and 0x40 == 0) raw[0] = (flags and 0x7f).toByte()
            val seconds = BigInteger(raw)
            // longValueExact() is only Android API 31+; bit length proves
            // the signed conversion on API 28/29 as well.
            return if (seconds.bitLength() <= 63) secondsToMillis(seconds.toLong()) else null
        }
        var digits = false
        var trailing = false
        var seconds = 0L
        for (byte in raw) {
            val ch = byte.toInt() and 255
            if (ch == 0 || ch == ' '.code) {
                if (digits) trailing = true
            } else {
                if (trailing || ch !in '0'.code..'7'.code) return null
                digits = true
                // The fixed-width 12-byte octal field cannot overflow Long.
                seconds = seconds * 8L + ch - '0'.code
            }
        }
        return if (digits) secondsToMillis(seconds) else null
    }

    /** PAX mtime is decimal signed seconds with optional fractional seconds.
     * Limit the text and arithmetic before accepting a millisecond value. */
    fun paxMillis(value: String): Long? {
        if (value.isEmpty() || value.length > 64) return null
        var cursor = 0
        val negative = value[0] == '-'
        if (negative || value[0] == '+') cursor++
        var seconds = 0L
        val wholeStart = cursor
        while (cursor < value.length && value[cursor] in '0'..'9') {
            val digit = value[cursor++] - '0'
            if (seconds > (MAX_MILLIS / 1000L - digit) / 10L) return null
            seconds = seconds * 10L + digit
        }
        if (wholeStart == cursor) return null
        var fraction = 0L
        var places = 0
        var subMillis = false
        if (cursor < value.length && value[cursor] == '.') {
            val fractionStart = ++cursor
            while (cursor < value.length && value[cursor] in '0'..'9') {
                val digit = value[cursor++] - '0'
                if (places < 3) fraction = fraction * 10L + digit else if (digit != 0) subMillis = true
                places++
            }
            if (fractionStart == cursor) return null
        }
        if (cursor != value.length) return null
        while (places < 3) { fraction *= 10L; places++ }
        val absolute = seconds * 1000L + fraction
        // Millisecond floor for a negative fractional Unix timestamp.
        return bounded(if (negative) -absolute - (if (subMillis) 1L else 0L) else absolute)
    }

    class NewFileTimestamp(private val identity: DirectSourceIdentity, private val millis: Long) {
        fun restore(file: File, size: Long) {
            // This is metadata only. Do not use a pathname-based fallback when
            // the FD-checked native path is unavailable or the filesystem refuses.
            try {
                RustBridge.lowspaceSetNewFileMtime(file.absolutePath, identity.device, identity.inode, size, millis)
            } catch (_: Exception) {
                // Unsupported time or storage type; payload proof remains mandatory.
            } catch (_: UnsatisfiedLinkError) {
                // An older JNI library cannot safely perform this best-effort operation.
            }
        }
    }

    /** Capture immediately after a successful CREATE_NEW, before writing data. */
    fun capture(file: File, millis: Long?): NewFileTimestamp? {
        if (millis == null || bounded(millis) == null || !RustBridge.isLoaded()) return null
        return try { NewFileTimestamp(directNamedIdentity(file), millis) } catch (_: Exception) { null }
    }
}
