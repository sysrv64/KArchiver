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

    // DOS directory, a LARGE header with a legacy/Unicode name pair, then inline UTF-8.
    private val extended = (
            "526172211a0700cf907300000d00000000000000ce0474e0802300000000000000000002000000000000000014300300" +
            "10000000646972801d7400833e0005000000050000000286a61036000000001430160020000000000000000000000064" +
            "69725c746573742e7478740004d50242354170420268656c6c6f8edd74008228000500000005000000024311773a0000" +
            "00001430080020000000d184d0b0d0b9d0bb776f726c64c43d7b00400700"
        ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun extractsUnicodeNamesAndExplicitDirectories() {
        val file = tmp.newFile("extended.rar").apply { writeBytes(extended) }
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val plan = engine.inspect(file, dest)
        assertEquals(plan.toString(), 1, plan.dirCount)
        assertEquals(2, plan.fileCount)
        val result = engine.run(file, dest)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertEquals("hello", File(dest, "dir/тест.txt").readText())
        assertEquals("world", File(dest, "файл").readText())
    }

    @Test fun validatesHighSizeWordsAndBothRarNamesBeforeWriting() {
        val start = 20 + 35
        val file = tmp.newFile("invalid.rar")
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val name = start + 40
        for ((at, value) in listOf(start + 32 to 1, start + 36 to 128, name to 47, name + 15 to 127)) {
            val bad = extended.clone()
            bad[at] = value.toByte()
            val crc = CRC32().apply { update(bad, start + 2, bad[start + 5].toInt() - 2) }.value
            bad[start] = crc.toByte()
            bad[start + 1] = (crc shr 8).toByte()
            file.writeBytes(bad)
            assertTrue(engine.run(file, dest) is LowSpaceRunResult.Failed)
            assertArrayEquals(bad, file.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
        }
    }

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

    // Generated with rars 0.13.3, level 3, visible UTF-8 names and optional file encryption.
    private val rar5 = (
            "526172211a070100c51a3332030100004abab3581103061c041c00278cc66900000452415253726172732f302e31332e" +
            "330a6d61726b65722d736368656d613d310a212ebddf1f02021c04981120bf0ecc4f800300106469722fd182d0b5d181" +
            "d1822e747874c2811934433fb224aecb8d2607d9435fea4a0e173abf81e264da8bc0ec87f0de12020203040320c24124" +
            "35000005612e74787461626319b23a3503050000"
        ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val protectedRar5 = (
            "526172211a070100c51a3332030100004abab3581103061c041c00278cc66900000452415253726172732f302e31332e" +
            "330a6d61726b65722d736368656d613d310a66ce430e5102033120049811208982bfb5800300106469722fd182d0b5d1" +
            "81d1822e747874300100030f7571bd3d228e5ab19fdb604ab661737ecb1a094e8fdcc8ab5299ab39c929868cee52cb65" +
            "6b9b24954f73bc4b28d5e690e63a08ab5a79d36450e266a9bb72f454586b41b2fdd17fb3442bc274587ccdb544020331" +
            "10040320d4d72f1b000005612e747874300100030f7571bd3d228e5ab19fdb604ab661737ec798ea892d265a38f05e14" +
            "3731eb61f5ee52cb656b9b24954f73bc4bc99e978577b88f5103abba998bc862d419b23a3503050000"
        ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun extractsRar5WithUtf8AndChecksPasswordBeforeCut() {
        for (encrypted in listOf(false, true)) {
            val bytes = if (encrypted) protectedRar5 else rar5
            val source = tmp.newFile().apply { writeBytes(bytes) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            val plan = engine.inspect(source, dest)
            if (!LowSpaceRustBridge.isAvailable()) {
                assertFalse(plan.eligible)
                continue
            }
            assertTrue(plan.toString(), plan.eligible)
            assertEquals(encrypted, plan.requiresPassword)
            assertEquals(2203L, plan.totalUncompressedBytes)
            if (encrypted) {
                for (password in listOf("", "wrong")) {
                    val failed = engine.run(source, dest, password = password.toCharArray()) as LowSpaceRunResult.Failed
                    assertEquals(if (password.isEmpty()) LowSpaceFailure.PASSWORD_REQUIRED else LowSpaceFailure.WRONG_PASSWORD, failed.failure)
                    assertArrayEquals(bytes, source.readBytes())
                    assertTrue(dest.listFiles()!!.isEmpty())
                }
            }
            val password = if (encrypted) "molt-check".toCharArray() else null
            val result = engine.run(source, dest, false, password = password)
            assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
            assertEquals("hello molt!".repeat(200), File(dest, "dir/тест.txt").readText())
            assertEquals("abc", File(dest, "a.txt").readText())
            assertArrayEquals(bytes.copyOf(16) + LowSpaceRar5.endHeader, source.readBytes())
        }
    }

    @Test fun storedRar5UsesCrcAndRejectsBrokenHeadersOrTrailingData() {
        val bytes = rar5.copyOf(16) + rar5.takeLast(34).toByteArray()
        val source = tmp.newFile("store.cbr")
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val dest = tmp.newFolder()
        for (bad in listOf(bytes + 1.toByte(), bytes.clone().apply { this[16] = 0 }, bytes.clone().apply { this[lastIndex - 8] = 0 })) {
            source.writeBytes(bad)
            assertTrue(engine.run(source, dest) is LowSpaceRunResult.Failed)
            assertArrayEquals(bad, source.readBytes())
        }
        source.writeBytes(bytes)
        val result = engine.run(source, dest)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertEquals("abc", File(dest, "a.txt").readText())
    }

    @Test fun rar5RemainderCanResumeAfterBatchBoundary() {
        val block = rar5.takeLast(34).take(26).toByteArray()
        val source = tmp.newFile("batch.rar")
        source.outputStream().use { out ->
            out.write(rar5.copyOf(16))
            repeat(70) { index ->
                index.toString().padStart(5, '0').toByteArray().copyInto(block, 18)
                val crc = CRC32().apply { update(block, 4, 19) }.value
                repeat(4) { block[it] = (crc shr (it * 8)).toByte() }
                out.write(block)
            }
            out.write(LowSpaceRar5.endHeader)
        }
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val dest = tmp.newFolder()
        var pause = false
        val result = engine.run(source, dest, false, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) pause = true
        }, isCancelled = { pause })
        assertTrue(result.toString(), result is LowSpaceRunResult.Paused)
        assertEquals(6, engine.inspect(source, dest).fileCount)
        assertTrue(engine.run(source, dest) is LowSpaceRunResult.Completed)
        assertEquals(70, dest.listFiles()!!.count { it.readText() == "abc" })
    }

    private fun ByteArray.updateFileHeaderCrc() {
        val checksum = CRC32().apply { update(this@updateFileHeaderCrc, 22, 35) }.value
        this[20] = checksum.toByte()
        this[21] = (checksum shr 8).toByte()
    }
}
