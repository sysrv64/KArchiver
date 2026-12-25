package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.UUID

/** A compressed stream has no safe intermediate cut. Decode with bounded
 * transfers and retain a seekable snapshot until all outputs verify. */
internal class MoltFrame private constructor(
    private val bytes: ByteArray?,
    private val spool: FileChannel?,
    val stagingFile: File?,
    override val length: Long,
    val packedDigest: String,
    val decodedDigest: String
) : RandomAccessSource {
    val scratchBytes: Long get() = if (spool != null && stagingFile == null) length else 0L

    override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
        if (offset < 0 || offset > length - count || count < 0) throw java.io.EOFException()
        if (bytes != null) {
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
        } else {
            val file = checkNotNull(spool)
            val target = ByteBuffer.wrap(buffer, dstOffset, count)
            var pos = offset
            while (target.hasRemaining()) {
                val n = file.read(target, pos)
                if (n <= 0) throw java.io.EOFException()
                pos += n
            }
        }
    }

    override fun close() {
        try {
            bytes?.fill(0)
            spool?.close()
        } finally {
            stagingFile?.delete()
        }
    }

    private class MemoryBuffer : ByteArrayOutputStream() {
        fun wipe() { buf.fill(0); reset() }
    }

    companion object {
        private const val MEMORY_BYTES = 8L * 1024 * 1024

        // Stable journal patches, two zero TAR blocks, or a valid frame encoding zero payload bytes.
        private val empty = mapOf(
            LowSpaceFormatKind.TAR_GZ to "1f8b080000000000000363601805a360148c5400002eafb5ef00040000",
            LowSpaceFormatKind.TAR_BZ2 to "425a683931415926535974f5adf70000044000c0000008200030802a6945ac38bb9229c28483a7ad6fb8",
            LowSpaceFormatKind.TAR_XZ to "fd377a585a000004e6d6b44604c0138008210116000000000000000098c64977e003ff000b5d00006ffdffffa3b77f46320000000c276920976378c300012f800800000043fbfd41b1c467fb020000000004595a",
            LowSpaceFormatKind.GZIP to "1f8b080000000000020303000000000000000000",
            LowSpaceFormatKind.BZIP2 to "425a683917724538509000000000",
            LowSpaceFormatKind.XZ to "fd377a585a000004e6d6b446000000001cdf44211fb6f37d010000000004595a",
            LowSpaceFormatKind.LZ4 to "04224d1860408200000000",
            LowSpaceFormatKind.ZSTD to "28b52ffd2000010000",
            LowSpaceFormatKind.TAR_ZST to "28b52ffd04584d00001000000100fb2b8005cdac85f0",
            LowSpaceFormatKind.TAR_LZ4 to "04224d186440a70e0000001f000100ffffffea50000000000000000000e8cca6d2"
        )

        fun trailer(kind: LowSpaceFormatKind): ByteArray? =
            empty[kind]?.chunked(2)?.map { it.toInt(16).toByte() }?.toByteArray()

        fun open(
            kind: LowSpaceFormatKind,
            source: RandomAccessSource,
            limits: LowSpaceLimits,
            scratchDir: File? = null,
            reserveBytes: Long = 0L,
            countOnly: Boolean = false,
            stagePlain: Boolean = false,
            isCancelled: () -> Boolean = { false }
        ): MoltFrame {
            val codec = when (kind) {
                LowSpaceFormatKind.TAR_GZ, LowSpaceFormatKind.GZIP -> 1
                LowSpaceFormatKind.TAR_BZ2, LowSpaceFormatKind.BZIP2 -> 2
                LowSpaceFormatKind.TAR_XZ, LowSpaceFormatKind.XZ -> 3
                LowSpaceFormatKind.TAR_ZST, LowSpaceFormatKind.ZSTD -> 4
                LowSpaceFormatKind.TAR_LZ4, LowSpaceFormatKind.LZ4 -> 5
                else -> error("Expected compressed stream")
            }
            val packedSize = source.length
            if (!RustBridge.isLoaded() || packedSize <= 0L) {
                throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_METHOD, "Compressed stream decoder unavailable")
            }
            val emptyFrame = checkNotNull(trailer(kind))
            if (packedSize == emptyFrame.size.toLong() &&
                LowSpaceZipFormat.readBytes(source, 0L, emptyFrame.size).contentEquals(emptyFrame)
            ) throw LowSpaceException(LowSpaceFailure.EMPTY, "Empty stream")
            if (packedSize <= emptyFrame.size) {
                throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Compressed stream cannot shrink")
            }

            val maxDecoded = if (kind.standaloneFrame) minOf(limits.maxEntryBytes, limits.maxTotalBytes)
                else limits.maxTotalBytes
            val memory = MemoryBuffer()
            var spool: FileChannel? = null
            var stage: File? = null
            var length = 0L
            var position = 0L
            val packedHash = sha256Digest()
            val decodedHash = sha256Digest()
            fun checkCancelled() {
                if (isCancelled()) throw LowSpaceException(LowSpaceFailure.CANCELLED, "Compressed stream paused")
            }
            fun checkSpace(bytes: Long) {
                val dir = checkNotNull(scratchDir)
                if (dir.usableSpace < reserveBytes || bytes > dir.usableSpace - reserveBytes) {
                    throw LowSpaceException(LowSpaceFailure.INSUFFICIENT_SPACE, "Not enough space for compressed stream staging")
                }
            }
            fun append(file: FileChannel, bytes: ByteArray, offset: Int, count: Int) {
                val buffer = ByteBuffer.wrap(bytes, offset, count)
                while (buffer.hasRemaining()) {
                    if (file.write(buffer) <= 0) throw java.io.IOException("Incomplete stream staging write")
                }
            }
            fun spill(initialBytes: Long) {
                val dir = scratchDir ?: throw LowSpaceException(
                    LowSpaceFailure.UNSUPPORTED_METHOD, "Compressed stream needs seekable staging"
                )
                if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
                    throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Cannot create compressed stream scratch directory")
                }
                checkSpace(initialBytes)
                val file = File(dir, ".karchiver-frame-${UUID.randomUUID()}.kpart")
                // Create and open in one operation; a concurrent symlink or existing file
                // must never receive decompressed bytes.
                spool = FileChannel.open(
                    file.toPath(), StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS
                )
                stage = file
                if (!stagePlain) {
                    // App-private scratch dies with its descriptor, even on process death.
                    if (!file.delete()) throw LowSpaceException(
                        LowSpaceFailure.IO_ERROR, "Cannot unlink private compressed stream scratch"
                    )
                    stage = null
                }
                val existing = memory.toByteArray()
                try { append(checkNotNull(spool), existing, 0, existing.size) }
                finally { existing.fill(0); memory.wipe() }
            }
            try {
                val input = object : InputStream() {
                    override fun read(): Int {
                        val one = ByteArray(1)
                        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
                    }
                    override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                        checkCancelled()
                        if (count == 0) return 0
                        if (position == packedSize) return -1
                        val size = minOf(count.toLong(), packedSize - position).toInt()
                        source.readFully(position, buffer, offset, size)
                        packedHash.update(buffer, offset, size)
                        position += size
                        return size
                    }
                }
                val output = object : OutputStream() {
                    override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
                    override fun write(buffer: ByteArray, offset: Int, count: Int) {
                        checkCancelled()
                        if (count > maxDecoded - length) {
                            throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "Compressed stream exceeds decoded size limit")
                        }
                        val newLength = length + count
                        LowSpaceZipFormat.checkCompressionRatio(kind.name, packedSize, newLength, limits)
                        decodedHash.update(buffer, offset, count)
                        if (!countOnly) {
                            if (spool == null && (stagePlain || newLength > MEMORY_BYTES)) spill(newLength)
                            val file = spool
                            if (file == null) memory.write(buffer, offset, count)
                            else {
                                checkSpace(count.toLong() + 4095L)
                                append(file, buffer, offset, count)
                            }
                        }
                        length = newLength
                    }
                }
                val valid = RustBridge.lowspaceStreamFrame(input, output, codec)
                checkCancelled()
                if (source.length != packedSize) {
                    throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Compressed stream length changed")
                }
                if (!valid || position != packedSize) {
                    throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Invalid or incomplete compressed stream")
                }
                if (stagePlain && spool == null) spill(0)
                if (stagePlain) spool?.force(true)
                val retainedBytes = if (spool == null && !countOnly) memory.toByteArray() else null
                return MoltFrame(
                    retainedBytes, spool, stage, length, packedHash.digest().toHex(), decodedHash.digest().toHex()
                ).also { spool = null; stage = null }
            } finally {
                memory.wipe()
                spool?.close()
                stage?.delete()
            }
        }
    }
}
