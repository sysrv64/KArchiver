package com.kerneldroid.karchiver.data.isolation

import com.kerneldroid.karchiver.data.PreviewEntry
import com.kerneldroid.karchiver.data.PreviewListing
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** The receiving application treats the isolated process as untrusted. */
internal object ZipInspectionWire {
    private const val MAGIC = 0x4b5a4931 // KZI1
    private const val VERSION = 1
    private const val HEADER_BYTES = 14L
    private const val ENTRY_BYTES = 25L

    data class Response(val workerUid: Int, val listing: PreviewListing)

    fun write(output: OutputStream, workerUid: Int, listing: PreviewListing) {
        require(listing.entries.size <= ClassicZipInspectionPolicy.MAX_ENTRIES)
        val data = DataOutputStream(output)
        data.writeInt(MAGIC)
        data.writeByte(VERSION)
        data.writeInt(workerUid)
        data.writeByte(if (listing.encrypted) 1 else 0)
        data.writeInt(listing.entries.size)
        var bytes = HEADER_BYTES
        for (entry in listing.entries) {
            val name = entry.name.toByteArray(Charsets.UTF_8)
            bytes += ENTRY_BYTES + name.size
            require(name.size <= ClassicZipInspectionPolicy.MAX_NAME_BYTES &&
                bytes <= ClassicZipInspectionPolicy.MAX_RESULT_BYTES &&
                entry.size >= 0 && entry.mode in 0..0x1ff)
            data.writeInt(name.size)
            data.write(name)
            data.writeLong(entry.size)
            data.writeLong(entry.modified)
            data.writeInt(entry.mode)
            data.writeByte((if (entry.isDir) 1 else 0) or (if (entry.encrypted) 2 else 0))
        }
        data.flush()
    }

    fun read(input: InputStream): Response {
        val data = DataInputStream(input)
        requireFrame(data.readInt() == MAGIC && data.readUnsignedByte() == VERSION)
        val workerUid = data.readInt()
        requireFrame(workerUid >= 0)
        val encrypted = data.readUnsignedByte()
        requireFrame(encrypted in 0..1)
        val count = data.readInt()
        requireFrame(count in 0..ClassicZipInspectionPolicy.MAX_ENTRIES)
        val entries = ArrayList<PreviewEntry>(count.coerceAtMost(4096))
        var bytes = HEADER_BYTES
        repeat(count) {
            val nameLength = data.readInt()
            requireFrame(nameLength in 0..ClassicZipInspectionPolicy.MAX_NAME_BYTES)
            bytes += ENTRY_BYTES + nameLength
            requireFrame(bytes <= ClassicZipInspectionPolicy.MAX_RESULT_BYTES)
            val nameBytes = ByteArray(nameLength)
            data.readFully(nameBytes)
            val name = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(nameBytes)).toString()
            val size = data.readLong()
            val modified = data.readLong()
            val mode = data.readInt()
            val flags = data.readUnsignedByte()
            requireFrame(size >= 0 && mode in 0..0x1ff && flags in 0..3)
            entries.add(PreviewEntry(name, size, flags and 1 != 0, flags and 2 != 0, modified, mode))
        }
        requireFrame(data.read() == -1 && (encrypted == 1) == entries.any { it.encrypted })
        return Response(workerUid, PreviewListing(entries, encrypted == 1))
    }

    private fun requireFrame(condition: Boolean) {
        if (!condition) throw IOException("Invalid isolated ZIP inspection response")
    }
}
