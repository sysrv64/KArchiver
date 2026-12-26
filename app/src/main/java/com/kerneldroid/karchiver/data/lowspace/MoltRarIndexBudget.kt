package com.kerneldroid.karchiver.data.lowspace

/** Bound the retained RAR model plus collision/output preflight path indexes.
 * The latter also materialize implicit parent paths. Charge their worst-case
 * UTF-16 key sizes even if multiple records later share the same parent. */
internal class MoltRarIndexBudget(maxHeapBytes: Long = Runtime.getRuntime().maxMemory()) {
    private var remaining = minOf(128L * 1024 * 1024, maxHeapBytes.coerceAtLeast(0) / 4L)

    private fun charge(bytes: Long) {
        if (bytes < 0 || bytes > remaining) throw LowSpaceException(
            LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "RAR index exceeds available memory budget"
        )
        remaining -= bytes
    }

    fun member(path: String, collisionKey: String) {
        requirePath(path)
        // StoredMember, list and hash-map slots, and independent normalized
        // keys (strings can use up to two bytes per UTF-16 code unit).
        charge(416L + 4L * (path.length.toLong() + collisionKey.length))
        for (i in collisionKey.indices) {
            if (collisionKey[i] == '/') charge(96L + 2L * i)
        }
    }

    companion object {
        private const val MAX_PATH_BYTES = 4095
        // A RAR 3/4 Unicode name can contain both an ANSI fallback and the
        // encoded Unicode name (2 bytes/character plus command flags).
        // Bound that encoded representation before allocating/decompressing;
        // the authoritative path and fallback are both checked separately.
        private const val MAX_DUAL_BYTES = 4 * (MAX_PATH_BYTES + 1)
        private fun tooLong(): Nothing = throw LowSpaceException(
            LowSpaceFailure.UNSAFE_PATH, "RAR member path exceeds practical filesystem length"
        )
        fun requireEncodedName(bytes: Int, legacyDual: Boolean = false) {
            if (bytes <= 0 || bytes > (if (legacyDual) MAX_DUAL_BYTES else MAX_PATH_BYTES)) tooLong()
        }

        fun requirePath(name: String) {
            if (name.isEmpty() || name.length > MAX_PATH_BYTES ||
                name.toByteArray(Charsets.UTF_8).size > MAX_PATH_BYTES) tooLong()
        }

        fun requireDecodedChars(chars: Int) {
            if (chars > MAX_PATH_BYTES) tooLong()
        }
    }
}
