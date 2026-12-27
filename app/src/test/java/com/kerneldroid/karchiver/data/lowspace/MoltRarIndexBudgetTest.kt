package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32

class MoltRarIndexBudgetTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun chargesModelCollisionAndImplicitParentKeysAndChecksUtf8Bytes() {
        val budget = MoltRarIndexBudget(4L * 1024)
        budget.member("a/b/c", "a/b/c")
        val failure = assertThrows(LowSpaceException::class.java) { budget.member("x/y/z", "x/y/z") }
        assertEquals(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, failure.failure)
        MoltRarIndexBudget.requirePath("я".repeat(2047))
        val invalid = assertThrows(LowSpaceException::class.java) {
            MoltRarIndexBudget.requirePath("я".repeat(2048))
        }
        assertEquals(LowSpaceFailure.UNSAFE_PATH, invalid.failure)
        MoltRarIndexBudget.requireEncodedName(16_384, legacyDual = true)
        assertThrows(LowSpaceException::class.java) { MoltRarIndexBudget.requireEncodedName(16_385, legacyDual = true) }
    }

    private fun vint(number: Int): ByteArray {
        var n = number
        return buildList<Byte> {
            do {
                val group = n and 127
                n = n ushr 7
                add((if (n == 0) group else 128 or group).toByte())
            } while (n != 0)
        }.toByteArray()
    }
    private fun header(data: ByteArray): ByteArray = (vint(data.size) + data).let {
        val crc = CRC32().apply { update(it) }.value
        ByteArray(4) { index -> (crc ushr (8 * index)).toByte() } + it
    }
    private fun archive5(paths: List<String>): ByteArray = ByteArrayOutputStream().apply {
        write(byteArrayOf(82, 97, 114, 33, 26, 7, 1, 0))
        write(header(byteArrayOf(1, 0, 0)))
        for (path in paths) {
            val name = path.toByteArray()
            val fields = byteArrayOf(2, 2, 0, 4, 0, 32) + ByteArray(4) +
                byteArrayOf(0, 0) + vint(name.size) + name
            write(header(fields))
        }
        write(LowSpaceRar5.endHeader)
    }.toByteArray()

    private fun archive4(paths: List<String>): ByteArray = ByteArrayOutputStream().apply {
        write("526172211a0700cf907300000d00000000000000".chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        for (path in paths) {
            val name = path.toByteArray()
            val block = ByteArray(32 + name.size)
            block[2] = 0x74
            block[4] = 0x80.toByte()
            block[5] = block.size.toByte()
            block[6] = (block.size ushr 8).toByte()
            block[15] = 2
            block[24] = 20
            block[25] = 0x30
            block[26] = name.size.toByte()
            block[27] = (name.size ushr 8).toByte()
            block[28] = 32
            name.copyInto(block, 32)
            val crc = CRC32().apply { update(block, 2, block.size - 2) }.value
            block[0] = crc.toByte()
            block[1] = (crc ushr 8).toByte()
            write(block)
        }
        write(LowSpaceRarFormat.endHeader)
    }.toByteArray()

    @Test fun refusesOversizedPathsAndDeepAncestorIndexesBeforeAnyOutputOrCut() {
        // Every component fits NAME_MAX. Only the complete path (first case)
        // or aggregate materialized ancestor keys (second case) is excessive.
        val tooLong = listOf("a/".repeat(2048) + "last")
        val tooManyAncestors = (0..99).map { "tree-$it/" + "d/".repeat(1400) + "file" }
        for (format in listOf(::archive4, ::archive5)) {
            for ((names, expected) in listOf(tooLong to LowSpaceFailure.UNSAFE_PATH,
                tooManyAncestors to LowSpaceFailure.RATIO_LIMIT_EXCEEDED)) {
                val bytes = format(names)
                val archive = File(tmp.root, "bounded.rar").apply { writeBytes(bytes) }
                val destination = tmp.newFolder()
                val engine = LowSpaceZipEngine(tmp.newFolder())
                val plan = engine.inspect(archive, destination)
                assertEquals(plan.toString(), expected, plan.failure)
                val actual = engine.run(archive, destination, false)
                assertTrue(actual.toString(), actual is LowSpaceRunResult.Failed)
                assertEquals(expected, (actual as LowSpaceRunResult.Failed).failure)
                assertArrayEquals(bytes, archive.readBytes())
                assertTrue(destination.listFiles()!!.isEmpty())
                assertNull(engine.loadPendingJob())
            }
            // A normal hierarchy is still accepted and extracted unchanged.
            val file = File(tmp.root, "ordinary.rar").apply { writeBytes(format(listOf("folder/file"))) }
            val destination = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            assertTrue(engine.inspect(file, destination).eligible)
            assertTrue(engine.run(file, destination, false) is LowSpaceRunResult.Completed)
            assertTrue(File(destination, "folder/file").isFile)
        }
    }
}
