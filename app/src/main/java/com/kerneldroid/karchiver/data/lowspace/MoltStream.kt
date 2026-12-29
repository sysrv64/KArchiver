package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import java.util.zip.CRC32

/** Bounded JNI transfers on the pinned descriptor, including SAF and Shizuku sources.
 * Positive codec values are LZMA2 dictionary sizes. Negative tags match stream_codec in Rust.
 */
internal object MoltStream {
    fun zipCodec(method: Int, flags: Int = 0): Int? = when (method) {
        9 -> -15 // Deflate64
        12 -> -2 // BZIP2
        14 -> if (flags and 0x0002 != 0) -12 else -11 // ZIP LZMA1, with/without required EOS
        20, 93 -> -3 // Historical and current Zstandard method IDs
        95 -> -13 // XZ
        98 -> -14 // PPMd variant I
        else -> null
    }

    fun decode(
        source: RandomAccessSource,
        offset: Long,
        end: Long,
        size: Long,
        expectedCrc: Long?,
        codec: Int,
        checkCancelled: () -> Unit,
        decrypt: ((ByteArray, Int, Int) -> Unit)? = null,
        filter: Int = 0,
        sevenZ: SevenZFolder? = null,
        consume: (ByteArray, Int, Int) -> Unit
    ) {
        var position = offset
        var written = 0L
        val crc = CRC32()
        val readError = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val input = object : java.io.InputStream() {
            override fun read(): Int {
                val single = ByteArray(1)
                return if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 255
            }

            override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                return try {
                    checkCancelled()
                    if (len == 0) return 0
                    if (position == end) return -1
                    val count = minOf(len.toLong(), end - position).toInt()
                    source.readFully(position, bytes, off, count)
                    decrypt?.invoke(bytes, off, count)
                    position += count
                    count
                } catch (t: Throwable) {
                    readError.compareAndSet(null, t)
                    -1
                }
            }
        }
        val output = object : java.io.OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)

            override fun write(bytes: ByteArray, off: Int, len: Int) {
                checkCancelled()
                if (len > size - written) {
                    throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Decoded output exceeds declared size")
                }
                if (expectedCrc != null) crc.update(bytes, off, len)
                consume(bytes, off, len)
                written += len
            }
        }
        val decoded = if (sevenZ != null) {
            RustBridge.lowspaceStreamSevenZCodec(input, output, codec, sevenZ.codecProperties,
                sevenZ.streamFilters, size)
        } else if (filter == 0) {
            RustBridge.lowspaceStreamCodec(input, output, codec, size)
        } else {
            RustBridge.lowspaceStreamFilteredCodec(input, output, codec, filter, size)
        }
        readError.get()?.let { throw it }
        if (!decoded ||
            position != end || written != size || (expectedCrc != null && crc.value != expectedCrc)
        ) {
            throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Compressed stream verification failed")
        }
    }
}
