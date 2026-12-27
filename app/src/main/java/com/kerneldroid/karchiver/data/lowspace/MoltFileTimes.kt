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
    private const val FILETIME_UNIX_OFFSET_MILLIS = 11_644_473_600_000L

    data class Rar5TimeHint(val declared: Boolean = false, val millis: Long? = null)
    data class NtfsTimeHint(val declared: Boolean = false, val millis: Long? = null)

    data class ZipTimeHint(
        val declared: Boolean = false, val millis: Long? = null,
        val unsignedMillis: Long? = null, val ntfs: NtfsTimeHint = NtfsTimeHint()
    )

    private fun bounded(millis: Long): Long? = millis.takeIf { it in MIN_MILLIS..MAX_MILLIS }

    private fun secondsToMillis(seconds: Long): Long? = try {
        bounded(Math.multiplyExact(seconds, 1000L))
    } catch (_: ArithmeticException) {
        null
    }

    /** Source filesystem timestamp from a verified regular-file descriptor. */
    fun sourceStatMillis(stat: android.system.StructStat): Long? = try {
        val stamp = if (android.os.Build.VERSION.SDK_INT >= 27) {
            java.time.Instant.ofEpochSecond(stat.st_mtim.tv_sec, stat.st_mtim.tv_nsec)
        } else {
            java.time.Instant.ofEpochSecond(stat.st_mtime)
        }
        bounded(stamp.toEpochMilli())
    } catch (_: Exception) {
        null
    }

    /** Windows FILETIME (also 7z timestamps) is an unsigned count of 100 ns
     * ticks since 1601-01-01 UTC. Valid civil dates fit a nonnegative Long;
     * an unsigned value with its top bit set is well outside our date range. */
    fun fileTimeMillis(ticks: Long): Long? = if (ticks < 0L) null
    else bounded(ticks / 10_000L - FILETIME_UNIX_OFFSET_MILLIS)

    /** RAR5 stores Unix seconds as uint32, including dates after 2038. */
    fun rar5UnixMillis(seconds: Long, nanos: Long = 0L): Long? =
        if (seconds !in 0L..0xffff_ffffL || nanos !in 0L..999_999_999L) null
        else bounded(seconds * 1000L + nanos / 1_000_000L)

    fun rar5ModifiedMillis(baseSeconds: Long?, extra: Rar5TimeHint): Long? {
        if (!extra.declared) return baseSeconds?.let { rar5UnixMillis(it) }
        // An inconsistent or out-of-range explicit time is not authoritative.
        // Keep the output bytes but omit this optional metadata.
        val millis = extra.millis ?: return null
        return millis.takeIf { baseSeconds == null || Math.floorDiv(it, 1000L) == baseSeconds }
    }

    /** The legacy RAR4 DOS mtime is local wall time. Its extended record can
     * add an odd second and top bytes of a fractional 100 ns tick count. */
    fun rar4ModifiedMillis(dos: Long, extraMode: Int, fractionTicks: Int, zone: ZoneId?): Long? {
        if (zone == null || fractionTicks !in 0..9_999_999) return null
        val base = zipDosMillis((dos ushr 16).toInt() and 0xffff, dos.toInt() and 0xffff, zone) ?: return null
        val extra = if (extraMode and 8 != 0) {
            (if (extraMode and 4 != 0) 1000L else 0L) + fractionTicks / 10_000L
        } else 0L
        return bounded(base + extra)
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

    /** PKWARE APPNOTE 4.5.5: four reserved bytes, then length-framed
     * attribute records. Tag 1 contains three little-endian FILETIMEs.
     * Only the modification time is restored; unknown attributes are ignored. */
    fun zipNtfsTime(bytes: ByteArray, start: Int, length: Int): NtfsTimeHint {
        val invalid = NtfsTimeHint(declared = true)
        if (length < 4 || start < 0 || start > bytes.size - length) return invalid
        if ((start until start + 4).any { bytes[it] != 0.toByte() }) return invalid
        val end = start + length
        var at = start + 4
        var modified = NtfsTimeHint()
        while (at < end) {
            if (end - at < 4) return invalid
            val tag = (bytes[at].toInt() and 255) or ((bytes[at + 1].toInt() and 255) shl 8)
            val size = (bytes[at + 2].toInt() and 255) or ((bytes[at + 3].toInt() and 255) shl 8)
            at += 4
            if (size > end - at) return invalid
            if (tag == 1) {
                if (modified.declared || size != 24) return invalid
                var ticks = 0L
                for (i in 0..7) ticks = ticks or ((bytes[at + i].toLong() and 255L) shl (8 * i))
                modified = NtfsTimeHint(declared = true, millis = fileTimeMillis(ticks))
            }
            at += size
        }
        return modified
    }

    fun zipModifiedMillis(
        central: ZipTimeHint, local: ZipTimeHint, date: Int, time: Int, zone: ZoneId?
    ): Long? {
        // Do not replace a malformed or inconsistent explicit timestamp with
        // an apparently authoritative DOS date. It is only an optional attribute.
        if ((central.declared && central.millis == null) || (local.declared && local.millis == null)) return null
        if (central.millis != null && local.millis != null && central.millis != local.millis) return null
        if ((central.ntfs.declared && central.ntfs.millis == null) || (local.ntfs.declared && local.ntfs.millis == null)) return null
        if (central.ntfs.millis != null && local.ntfs.millis != null && central.ntfs.millis != local.ntfs.millis) return null
        (central.ntfs.millis ?: local.ntfs.millis)?.let { highPrecision ->
            // UTC FILETIME disambiguates the signed/unsigned UT extension,
            // and supplies sub-second precision. Do not guess if explicit
            // times disagree even at the UT extension's one-second precision.
            val wholeSecond = Math.floorDiv(highPrecision, 1000L) * 1000L
            for (utc in listOf(central, local)) {
                if (utc.declared && wholeSecond != utc.millis && wholeSecond != utc.unsignedMillis) return null
            }
            return highPrecision
        }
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
                // Store-only operations may never have needed the lazy JNI
                // loader before staging. Do not silently miss their mtime
                // on first use, even when the native library is available.
                if (bounded(millis) == null || !RustBridge.isLoaded()) return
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
