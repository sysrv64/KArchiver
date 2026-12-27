package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPInputStream

class MoltTarBoundsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun checksum(header: ByteArray) {
        header.fill(' '.code.toByte(), 148, 156)
        val sum = header.sumOf { it.toInt() and 255 }.toString(8).padStart(6, '0')
        (sum + "\u0000 ").toByteArray().copyInto(header, 148)
    }

    private fun header(name: String, size: Int, type: Char = '0'): ByteArray = ByteArray(512).apply {
        name.toByteArray().copyInto(this, 0)
        "0000644\u0000".toByteArray().copyInto(this, 100)
        "0000000\u0000".toByteArray().copyInto(this, 108)
        "0000000\u0000".toByteArray().copyInto(this, 116)
        (size.toString(8).padStart(11, '0') + "\u0000").toByteArray().copyInto(this, 124)
        "00000000000\u0000".toByteArray().copyInto(this, 136)
        this[156] = type.code.toByte()
        "ustar\u000000".toByteArray().copyInto(this, 257)
        checksum(this)
    }

    private fun record(key: String, value: String): ByteArray {
        val body = "$key=$value\n".toByteArray()
        var length = body.size + 2
        while (length != length.toString().length + 1 + body.size) {
            length = length.toString().length + 1 + body.size
        }
        return "$length ".toByteArray() + body
    }

    private fun padded(bytes: ByteArray): ByteArray =
        bytes.copyOf(((bytes.size + 511) / 512) * 512)

    private class Bytes(private val bytes: ByteArray) : RandomAccessSource {
        override val length: Long = bytes.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) =
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count).let { Unit }
        override fun close() = Unit
    }

    @Test fun ordinaryTarAcceptsCanonicalOctalBlankSizeAndPositiveBase256() {
        val leadingSpaces = header("spaced", 3).apply {
            "         03\u0000".toByteArray().copyInto(this, 124)
            checksum(this)
        }
        val base256 = header("binary", 3).apply {
            fill(0, 124, 136)
            this[124] = 0x80.toByte()
            this[135] = 3
            checksum(this)
        }
        val blank = header("empty", 0).apply {
            fill(' '.code.toByte(), 124, 136)
            checksum(this)
        }
        val content = byteArrayOf(1, 2, 3)
        val original = leadingSpaces + padded(content) + base256 + padded(content) + blank + ByteArray(1024)
        val src = tmp.newFile("numeric.tar").apply { writeBytes(original) }
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val plan = engine.inspect(src, dest)
        assertTrue(plan.toString(), plan.eligible)
        assertEquals(3, plan.fileCount)
        val result = engine.run(src, dest, deleteEmptyZip = false)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertArrayEquals(content, File(dest, "spaced").readBytes())
        assertArrayEquals(content, File(dest, "binary").readBytes())
        assertEquals(0L, File(dest, "empty").length())
    }

    @Test fun malformedTarSizeChecksumAndNegativeBase256DoNotAuthorizeCuts() {
        val good = header("small", 3)
        val bad = listOf(
            good.clone().apply { fill(0, 124, 136); this[125] = '3'.code.toByte(); checksum(this) },
            good.clone().apply { fill(0, 124, 136); this[124] = '3'.code.toByte(); this[130] = '7'.code.toByte(); checksum(this) },
            good.clone().apply { fill(0, 124, 136); this[124] = '3'.code.toByte(); this[130] = 'x'.code.toByte(); checksum(this) },
            good.clone().apply { this[155] = '7'.code.toByte() }, // checksum suffix hidden after NUL
            good.clone().apply { fill(0xff.toByte(), 124, 136); checksum(this) }, // negative binary size
            good.clone().apply { fill(0xff.toByte(), 124, 136); this[124] = 0x80.toByte(); checksum(this) }, // overflow
        )
        for (h in bad) {
            val original = h + padded(byteArrayOf(1, 2, 3)) + ByteArray(1024)
            val src = File(tmp.newFolder(), "bad-number.tar").apply { writeBytes(original) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            val plan = engine.inspect(src, dest)
            assertFalse(plan.toString(), plan.eligible)
            assertEquals(LowSpaceFailure.BAD_FORMAT, plan.failure)
            assertTrue(engine.run(src, dest) is LowSpaceRunResult.Failed)
            assertArrayEquals(original, src.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
        }
    }

    @Test fun refusesUnmaterializablePaxPathsAndExcessivePrefixChains() {
        val longPath = record("path", "a/".repeat(2200) + "file.dat")
        val utf8Path = record("path", ("層".repeat(80) + "/").repeat(18) + "file.dat")
        val comment = record("comment", "ordinary metadata")
        val plusManyPrefixes = ByteArrayOutputStream().apply {
            repeat(65) {
                write(header("PaxHeader", comment.size, 'x'))
                write(padded(comment))
            }
            write(header("file.dat", 0))
            write(ByteArray(1024))
        }.toByteArray()
        for ((index, original) in listOf(
            header("PaxHeader", longPath.size, 'x') + padded(longPath) + header("file.dat", 0) + ByteArray(1024),
            header("PaxHeader", utf8Path.size, 'x') + padded(utf8Path) + header("file.dat", 0) + ByteArray(1024),
            plusManyPrefixes
        ).withIndex()) {
            val src = File(tmp.newFolder(), "bad-meta-$index.tar").apply { writeBytes(original) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            val plan = engine.inspect(src, dest)
            assertFalse(plan.toString(), plan.eligible)
            assertEquals(if (index < 2) LowSpaceFailure.UNSAFE_PATH else LowSpaceFailure.UNSUPPORTED_METHOD, plan.failure)
            assertTrue(engine.run(src, dest) is LowSpaceRunResult.Failed)
            assertArrayEquals(original, src.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
        }
    }

    @Test fun retainedIndexAndSparseMapsRespectHeapBudgetBeforeCallbacks() {
        val data = ByteArrayOutputStream().apply {
            repeat(100) { index -> write(header("entry-$index", 0)) }
            write(ByteArray(1024))
        }.toByteArray()
        assertEquals(100, LowSpaceTarFormat.parse(Bytes(data), maxHeapBytes = 1024 * 1024L).entries.size)
        var callbacks = 0
        val bounded = assertThrows(LowSpaceException::class.java) {
            LowSpaceTarFormat.parse(Bytes(data), maxHeapBytes = 32 * 1024L) { callbacks++ }
        }
        assertEquals(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, bounded.failure)
        assertTrue(callbacks in 1..20)

        val sparse = requireNotNull(javaClass.getResourceAsStream("/molt/oldgnu-sparse.tar.gz"))
            .use { GZIPInputStream(it).use { input -> input.readBytes() } }
        callbacks = 0
        val sparseBounded = assertThrows(LowSpaceException::class.java) {
            LowSpaceTarFormat.parse(Bytes(sparse), maxHeapBytes = 8 * 1024L) { callbacks++ }
        }
        assertEquals(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, sparseBounded.failure)
        assertEquals(0, callbacks)
    }
}
