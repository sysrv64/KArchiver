package com.kerneldroid.karchiver.data.isolation

/** Conservative admission policy for the first isolated inspection route.
 * Only conventional small central directories are selected; everything else retains its
 * existing format-specific route. This is not a ZIP validator or an extraction policy.
 */
internal object ClassicZipInspectionPolicy {
    const val MAX_ENTRIES = 16_384
    const val MAX_CENTRAL_BYTES = 2 * 1024 * 1024
    const val MAX_EOCD_WINDOW = 65_535 + 22
    const val MAX_RESULT_BYTES = 16 * 1024 * 1024
    // Each ZIP name may decode to up to 3 UTF-8 bytes per original input byte.
    const val MAX_NAME_BYTES = 65_535 * 3

    fun admitted(tail: ByteArray, fileSize: Long): Boolean {
        if (tail.size < 22 || tail.size > MAX_EOCD_WINDOW || fileSize < tail.size) return false
        val tailOffset = fileSize - tail.size
        for (offset in tail.size - 22 downTo 0) {
            if (u32(tail, offset) != 0x06054b50L) continue
            if (u16(tail, offset + 20) != tail.size - offset - 22) continue
            val disk = u16(tail, offset + 4)
            val centralDisk = u16(tail, offset + 6)
            val diskEntries = u16(tail, offset + 8)
            val entries = u16(tail, offset + 10)
            val centralBytes = u32(tail, offset + 12)
            val centralOffset = u32(tail, offset + 16)
            return disk == 0 && centralDisk == 0 && entries == diskEntries &&
                entries <= MAX_ENTRIES && centralBytes <= MAX_CENTRAL_BYTES &&
                centralBytes >= entries * 46L &&
                centralOffset + centralBytes == tailOffset + offset
        }
        return false
    }

    fun isClassicSibling(zipName: String, siblingName: String): Boolean {
        val base = zipName.lowercase(java.util.Locale.ROOT).removeSuffix(".zip")
        val sibling = siblingName.lowercase(java.util.Locale.ROOT)
        val prefix = "$base.z"
        return sibling.startsWith(prefix) && sibling.length > prefix.length &&
            sibling.substring(prefix.length).all { it in '0'..'9' }
    }

    private fun u16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 255) or ((bytes[offset + 1].toInt() and 255) shl 8)

    private fun u32(bytes: ByteArray, offset: Int): Long =
        u16(bytes, offset).toLong() or (u16(bytes, offset + 2).toLong() shl 16)
}
