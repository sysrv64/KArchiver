package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.CRC32

class LowSpaceRarFormatTest {
    @get:Rule val tmp = TemporaryFolder()

    // Two stored members, independently readable by libarchive.
    private val sample = (
        "526172211a0700cf907300000d00000000000000" +
            "7d2b740080250005000000050000000286a61036000000001430050020000000612e74787468656c6c6f" +
            "367374008025000500000005000000024311773a000000001430050020000000622e747874776f726c64" +
            "c43d7b00400700"
        ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun decodesIndependentCompressedMembersThroughRars() {
        // Produced by rars unpack29_encode_literals("hello").
        val payload = "08ccc00000000000000c9b5837142bffbadb8a1f8190"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val bytes = (sample.copyOf(57) + payload + sample.copyOfRange(62, sample.size)).apply {
            this[27] = payload.size.toByte()
            this[44] = 29
            this[45] = 0x33
            updateFileHeaderCrc()
        }
        val source = tmp.newFile("compressed.rar").apply { writeBytes(bytes) }
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val dest = tmp.newFolder()
        if (!LowSpaceRustBridge.isAvailable()) {
            assertFalse(engine.inspect(source, dest).eligible)
            return
        }
        assertEquals(10L, engine.inspect(source, dest).totalUncompressedBytes)
        val damaged = bytes.clone().apply { this[36] = 0; updateFileHeaderCrc() }
        source.writeBytes(damaged)
        assertTrue(engine.run(source, dest) is LowSpaceRunResult.Failed)
        assertArrayEquals(damaged, source.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
        source.writeBytes(bytes)
        assertTrue(engine.run(source, dest, false) is LowSpaceRunResult.Completed)
        assertEquals("hello", File(dest, "a.txt").readText())
        assertEquals("world", File(dest, "b.txt").readText())
        source.writeBytes(bytes)
        assertTrue(engine.run(source, dest, false) is LowSpaceRunResult.Completed)
    }

    @Test fun storesVerifiedMembersAndLeavesAValidEmptyArchive() {
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val source = tmp.newFile("test.rar").apply { writeBytes(sample) }
        val dest = tmp.newFolder()
        val plan = engine.inspect(source, dest)
        assertTrue(plan.eligible)
        assertEquals(LowSpaceFormatKind.RAR, plan.formatKind)
        assertEquals(10L, plan.totalUncompressedBytes)
        assertTrue(engine.run(source, dest, false) is LowSpaceRunResult.Completed)
        assertEquals("hello", File(dest, "a.txt").readText())
        assertEquals("world", File(dest, "b.txt").readText())
        assertArrayEquals(sample.take(20).toByteArray() + sample.takeLast(7).toByteArray(), source.readBytes())
    }

    @Test fun rejectsBadCrcEvenWhenAnExistingOutputMatchesTheDamagedBytes() {
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val bad = sample.clone().apply { this[57] = 'j'.code.toByte() }
        val source = tmp.newFile("test.cbr").apply { writeBytes(bad) }
        val dest = tmp.newFolder()
        repeat(2) {
            val result = engine.run(source, dest) as LowSpaceRunResult.Failed
            assertEquals(LowSpaceFailure.VERIFY_FAILED, result.failure)
            assertArrayEquals(bad, source.readBytes())
            assertFalse(File(dest, "b.txt").exists())
            File(dest, "a.txt").writeText("jello")
        }
    }

    @Test fun rejectsSolidEncryptedCompressedSplitAndMalformedLayoutsBeforeAnyCut() {
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val source = tmp.newFile("test.rar")
        val dest = tmp.newFolder()
        val invalid = listOf(1, 2, 4, 16, 256).map { flags ->
            sample.clone().apply {
                this[23] = flags.toByte()
                this[24] = (0x80 or (flags shr 8)).toByte()
                updateFileHeaderCrc()
            }
        } + listOf(sample + 0.toByte(), sample.copyOf(95), sample.clone().apply {
            this[45] = 0x33
            updateFileHeaderCrc()
        }, sample.clone().apply { this[20] = 0 })
        for (bytes in invalid) {
            source.writeBytes(bytes)
            assertFalse(engine.inspect(source, dest).eligible)
            assertTrue(engine.run(source, dest) is LowSpaceRunResult.Failed)
            assertArrayEquals(bytes, source.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
        }
    }

    private fun ByteArray.updateFileHeaderCrc() {
        val checksum = CRC32().apply { update(this@updateFileHeaderCrc, 22, 35) }.value
        this[20] = checksum.toByte()
        this[21] = (checksum shr 8).toByte()
    }
}
