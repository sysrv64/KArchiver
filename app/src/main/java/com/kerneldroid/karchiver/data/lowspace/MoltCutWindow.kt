package com.kerneldroid.karchiver.data.lowspace

import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption

/**
 * Window bytes in either a fresh in-memory cut or a pinned, authenticated journal
 * sidecar. Recovery never needs two trailer-sized arrays. The sidecar reader
 * snapshots the digest of each block during full SHA-256 authentication and
 * verifies every block read thereafter, before exposing any bytes to the engine.
 */
internal interface MoltCutWindow : Closeable {
    val size: Int
    fun readFully(offset: Int, buffer: ByteArray, dstOffset: Int, count: Int)
    fun isEmpty(): Boolean = size == 0
    fun isNotEmpty(): Boolean = size != 0
    fun contentEquals(expected: ByteArray?): Boolean {
        if (expected == null || size != expected.size) return false
        val buffer = ByteArray(minOf(size, CUT_WINDOW_BLOCK_BYTES))
        var at = 0
        while (at < size) {
            val count = minOf(buffer.size, size - at)
            readFully(at, buffer, 0, count)
            for (i in 0 until count) if (expected[at + i] != buffer[i]) return false
            at += count
        }
        return true
    }

    /** Only callers with an independently bounded geometry may materialize a window. */
    fun smallBytes(max: Int): ByteArray? = if (size > max) null else ByteArray(size).also {
        readFully(0, it, 0, size)
    }
}

internal class HeapCutWindow(private val bytes: ByteArray) : MoltCutWindow {
    override val size: Int get() = bytes.size
    override fun readFully(offset: Int, buffer: ByteArray, dstOffset: Int, count: Int) {
        bytes.copyInto(buffer, dstOffset, offset, offset + count)
    }
    override fun close() = Unit
}

/** Borrow a range from the unchanged source until its original bytes have
 * been copied into the durable WAL. Never use this for apply/rollback after
 * the archive may have been modified. */
internal class SourceCutWindow(private val source: RandomAccessSource, private val start: Long,
                               override val size: Int) : MoltCutWindow {
    init { require(size >= 0 && start >= 0 && start <= source.length - size) }
    override fun readFully(offset: Int, buffer: ByteArray, dstOffset: Int, count: Int) {
        if (offset < 0 || count < 0 || offset > size - count) throw EOFException("Outside source cut window")
        source.readFully(start + offset, buffer, dstOffset, count)
    }
    override fun close() = Unit
}

internal fun MoltCutWindow.digestHex(isCancelled: () -> Boolean): String {
    val digest = sha256Digest()
    val buffer = ByteArray(minOf(size, CUT_WINDOW_BLOCK_BYTES))
    var at = 0
    while (at < size) {
        if (isCancelled()) throw LowSpaceException(LowSpaceFailure.CANCELLED, "Cancelled while planning trailer")
        val count = minOf(size - at, buffer.size)
        readFully(at, buffer, 0, count)
        digest.update(buffer, 0, count)
        at += count
    }
    return digest.digest().toHex()
}

internal const val CUT_WINDOW_BLOCK_BYTES = 64 * 1024

internal class VerifiedCutWindow private constructor(
    private val channel: FileChannel,
    override val size: Int,
    private val blockHashes: List<ByteArray>
) : MoltCutWindow {
    private val block = ByteArray(minOf(size, CUT_WINDOW_BLOCK_BYTES))
    private var cachedIndex = -1

    override fun readFully(offset: Int, buffer: ByteArray, dstOffset: Int, count: Int) {
        if (offset < 0 || count < 0 || offset > size - count ||
            dstOffset < 0 || dstOffset > buffer.size - count
        ) throw EOFException("Outside journal trailer")
        var at = offset
        var dst = dstOffset
        var left = count
        while (left > 0) {
            val index = at / CUT_WINDOW_BLOCK_BYTES
            val inBlock = at % CUT_WINDOW_BLOCK_BYTES
            val available = minOf(CUT_WINDOW_BLOCK_BYTES, size - index * CUT_WINDOW_BLOCK_BYTES)
            if (cachedIndex != index) {
                // A failed read/verification cannot leave a previously valid cache
                // index pointing into a partially overwritten buffer.
                cachedIndex = -1
                channel.readExact(index.toLong() * CUT_WINDOW_BLOCK_BYTES, block, available)
                val digest = sha256Digest().apply { update(block, 0, available) }.digest()
                if (!digest.contentEquals(blockHashes[index]) || channel.size() != size.toLong()) {
                    throw corruptWindow("patch changed after authentication")
                }
                cachedIndex = index
            }
            val copied = minOf(left, available - inBlock)
            block.copyInto(buffer, dst, inBlock, inBlock + copied)
            at += copied
            dst += copied
            left -= copied
        }
    }

    override fun close() = channel.close()

    companion object {
        fun open(file: File, size: Int, expectedSha: String): VerifiedCutWindow {
            val path = file.toPath()
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || file.length() != size.toLong()) {
                throw corruptWindow("patch length or type")
            }
            val channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
            try {
                val blocks = ArrayList<ByteArray>()
                val digest = sha256Digest()
                val data = ByteArray(minOf(size, CUT_WINDOW_BLOCK_BYTES))
                var at = 0
                while (at < size) {
                    val count = minOf(data.size, size - at)
                    channel.readExact(at.toLong(), data, count)
                    digest.update(data, 0, count)
                    blocks += sha256Digest().apply { update(data, 0, count) }.digest()
                    at += count
                }
                if (channel.size() != size.toLong() || digest.digest().toHex() != expectedSha) {
                    throw corruptWindow("patch checksum or length")
                }
                return VerifiedCutWindow(channel, size, blocks)
            } catch (failure: Throwable) {
                runCatching { channel.close() }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
        }
    }
}

private fun FileChannel.readExact(offset: Long, bytes: ByteArray, count: Int) {
    val dst = ByteBuffer.wrap(bytes, 0, count)
    var at = offset
    while (dst.hasRemaining()) {
        val n = read(dst, at)
        if (n <= 0) throw corruptWindow("short patch read")
        at += n
    }
}

private fun corruptWindow(detail: String) = LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, detail)

/** Owns both pinned descriptors for a loaded intent. Heap-backed fresh cuts have no resources. */
internal class MoltJournalWindows(val replacement: MoltCutWindow, val before: MoltCutWindow) : Closeable {
    override fun close() {
        replacement.use {
            before.close()
        }
    }
}
