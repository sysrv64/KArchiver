package com.kerneldroid.karchiver.data.isolation

/** Resource and protocol limits shared by the client and isolated worker. */
internal object ArchiveInspectionPolicy {
    const val MAX_ENTRIES = 65_536
    const val MAX_SIFT_ENTRIES = 16_384
    const val MAX_RESULT_BYTES = 16 * 1024 * 1024
    const val MAX_NAME_BYTES = 65_535 * 3
    const val MAX_HINT_BYTES = 4_096
    const val MAX_PASSWORD_BYTES = 4_096
    const val MAX_INPUTS = 192
    const val MAX_TRANSACTION_BYTES = 64L * 1024 * 1024 * 1024
    const val TRANSACTION_TIMEOUT_MS = 300_000L
    const val TRANSACTION_ACTION = "com.kerneldroid.karchiver.ARCHIVE_TRANSACTION"
    const val TIMEOUT_MS = 30_000L
    const val MAX_INFLIGHT_REQUESTS = 2

    fun acceptsNameHint(name: String): Boolean =
        name.isNotEmpty() && name.length <= MAX_HINT_BYTES &&
            name != "." && name != ".." && '/' !in name && '\\' !in name && '\u0000' !in name &&
            name.toByteArray(Charsets.UTF_8).size <= MAX_HINT_BYTES

    /** Match the existing UTF-8 encoder's replacement of unpaired UTF-16 units. */
    fun acceptsPasswordLength(chars: CharArray?): Boolean {
        if (chars == null) return true
        if (chars.size > MAX_PASSWORD_BYTES) return false
        var bytes = 0
        var i = 0
        while (i < chars.size) {
            val c = chars[i++]
            bytes += when {
                c.code < 0x80 -> 1
                c.code < 0x800 -> 2
                c.isHighSurrogate() && i < chars.size && chars[i].isLowSurrogate() -> {
                    i++
                    4
                }
                c.isSurrogate() -> 1 // Java UTF-8 encoder replacement byte '?'
                else -> 3
            }
            if (bytes > MAX_PASSWORD_BYTES) return false
        }
        return true
    }
}

internal enum class ArchiveInspectionStatus(val code: Int, val message: String) {
    INVALID(-1, "invalid archive or security violation in isolated inspection"),
    PASSWORD_REQUIRED(-2, "password required"),
    WRONG_PASSWORD(-3, "wrong password"),
    LIMIT(-4, "limit exceeded in isolated archive inspection"),
    UNSUPPORTED(-5, "unsupported isolated archive inspection format"),
    FAILED(-6, "isolated archive inspection failed; no unsafe retry"),
    CANCELLED(-7, "cancelled"),
    // Client-side lifecycle outcomes only, never a native/IPC status.
    BUSY(-8, "isolated archive inspection busy; retry later"),
    TIMEOUT(-9, "isolated archive inspection timed out"),
    UNAVAILABLE(-10, "isolated archive inspection service unavailable"),
    INTERRUPTED(-11, "isolated archive inspection worker disconnected");

    companion object {
        fun fromCode(code: Int): ArchiveInspectionStatus? = entries.firstOrNull { it.code in -7..-1 && it.code == code }
    }
}

internal class IsolatedInspectionException(
    val status: ArchiveInspectionStatus = ArchiveInspectionStatus.FAILED
) : SecurityException(status.message)
