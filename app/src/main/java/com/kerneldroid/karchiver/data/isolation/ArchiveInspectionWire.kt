package com.kerneldroid.karchiver.data.isolation

import com.kerneldroid.karchiver.data.PreviewEntry
import com.kerneldroid.karchiver.data.PreviewListing
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction

/** The receiving application validates a bounded PRIVATE snapshot, never a live worker mapping. */
internal object ArchiveInspectionWire {
    internal const val MAGIC = 0x4b414932 // KAI2
    internal const val VERSION = 2
    internal const val HEADER_BYTES = 10
    internal const val ENTRY_BYTES = 25

    fun read(snapshot: ByteArray, checkActive: () -> Unit = {}): PreviewListing {
        requireFrame(snapshot.size in HEADER_BYTES..ArchiveInspectionPolicy.MAX_RESULT_BYTES)
        val data = ByteBuffer.wrap(snapshot).order(ByteOrder.BIG_ENDIAN)
        requireFrame(data.int == MAGIC && data.get().toInt() == VERSION)
        val encrypted = data.get().toInt()
        requireFrame(encrypted in 0..1)
        val count = data.int
        requireFrame(count in 0..ArchiveInspectionPolicy.MAX_ENTRIES &&
            count <= data.remaining() / ENTRY_BYTES)
        val entries = ArrayList<PreviewEntry>(count.coerceAtMost(4096))
        var anyEncrypted = false
        repeat(count) {
            checkActive()
            requireFrame(data.remaining() >= ENTRY_BYTES)
            val nameLength = data.int
            requireFrame(nameLength in 0..ArchiveInspectionPolicy.MAX_NAME_BYTES &&
                nameLength <= data.remaining() - (ENTRY_BYTES - Int.SIZE_BYTES))
            // The immutable private snapshot remains alive for this bounded decode.
            val nameBytes = data.slice().apply { limit(nameLength) }
            val name = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(nameBytes).toString()
            data.position(data.position() + nameLength)
            val size = data.long
            val modified = data.long
            val mode = data.int
            val flags = data.get().toInt()
            requireFrame(size >= 0 && modified >= 0 && mode in 0..0x1ff && flags in 0..3)
            val entryEncrypted = (flags and 2) != 0
            anyEncrypted = anyEncrypted || entryEncrypted
            entries.add(PreviewEntry(name, size, (flags and 1) != 0, entryEncrypted, modified, mode))
        }
        requireFrame(!data.hasRemaining() && (encrypted == 1) == anyEncrypted)
        return PreviewListing(entries, encrypted == 1)
    }

    private fun requireFrame(condition: Boolean) {
        if (!condition) throw IOException("Invalid isolated archive inspection response")
    }
}
