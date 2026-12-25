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

    @Test fun acceptsIndependent20And26CodecsWithoutGuessingTheirHeader() {
        // unpack20_encode_literals("hello"), inside an independently terminated RAR4 container.
        val packed = "0808000000000000008bb483041fffc52b".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        for (version in listOf(20, 26)) {
            val bytes = (sample.copyOf(57) + packed + sample.copyOfRange(62, sample.size)).apply {
                this[27] = packed.size.toByte()
                this[44] = version.toByte()
                this[45] = 0x33
                updateFileHeaderCrc()
            }
            val source = tmp.newFile("v$version.cbr").apply { writeBytes(bytes) }
            val engine = LowSpaceZipEngine(tmp.newFolder())
            val dest = tmp.newFolder()
            if (!LowSpaceRustBridge.isAvailable()) {
                assertFalse(engine.inspect(source, dest).eligible)
                continue
            }
            val result = engine.run(source, dest, false)
            assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
            assertEquals("hello", File(dest, "a.txt").readText())
            assertEquals("world", File(dest, "b.txt").readText())
            assertArrayEquals(sample.copyOf(20) + LowSpaceRarFormat.endHeader, source.readBytes())
        }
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

    @Test fun checksRar4ExtendedTimesBeforeReadingThePayload() {
        val source = tmp.newFile("time.rar")
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        fun archive(mode: Int) = (sample.copyOf(57) + byteArrayOf(0, mode.toByte(), 1, 2, 3) +
            sample.copyOfRange(57, sample.size)).apply {
            this[24] = 0x90.toByte()
            this[25] = 42
            updateFileHeaderCrc()
        }
        val truncated = archive(0xb8)
        source.writeBytes(truncated)
        assertFalse(engine.inspect(source, dest).eligible)
        assertArrayEquals(truncated, source.readBytes())
        source.writeBytes(archive(0xb0))
        assertTrue(engine.run(source, dest) is LowSpaceRunResult.Completed)
        assertEquals("hello", File(dest, "a.txt").readText())
    }

    @Test fun verifiesSaltedRar4BeforePublishingPlaintextSuffix() {
        // rars 0.13.3 Rar40, stored, with creator marker.
        val protected = (
            "526172211a0700cf907300000d0000000000000069757a00c024001c0000001c00000000278cc669000000001d30" +
            "04000000000052415253726172732f302e31332e330a6d61726b65722d736368656d613d310a1cfb742484320010" +
            "0000000b0000000085114a0d000000001d300a00200000007365637265742e747874af0709daa22c6c0e7f058464" +
            "03916e7498368a7e3fd20133c43d7b00400700"
        ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val bytes = protected.copyOf(protected.size - 7) + sample.copyOfRange(20, sample.size)
        val file = tmp.newFile("mixed.rar").apply { writeBytes(bytes) }
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        if (!LowSpaceRustBridge.isAvailable()) {
            assertFalse(engine.inspect(file, dest).eligible)
            return
        }
        assertTrue(engine.inspect(file, dest).requiresPassword)
        for (pw in listOf(null, "invalid")) {
            val result = engine.run(file, dest, password = pw?.toCharArray()) as LowSpaceRunResult.Failed
            assertEquals(if (pw == null) LowSpaceFailure.PASSWORD_REQUIRED else LowSpaceFailure.WRONG_PASSWORD, result.failure)
            assertArrayEquals(bytes, file.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
        }
        val result = engine.run(file, dest, password = "molt-test".toCharArray())
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertEquals("hello world", File(dest, "secret.txt").readText())
        assertEquals("world", File(dest, "b.txt").readText())
    }

    @Test fun seekableLegacyRarSourceKeepsOriginalEncryptedMetadata() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val bytes = (
            "526172211a0700cf907300000d0000000000000069757a00c024001c0000001c00000000278cc669000000001d30" +
            "04000000000052415253726172732f302e31332e330a6d61726b65722d736368656d613d310a1cfb742484320010" +
            "0000000b0000000085114a0d000000001d300a00200000007365637265742e747874af0709daa22c6c0e7f058464" +
            "03916e7498368a7e3fd20133c43d7b00400700"
        ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val source = object : RandomAccessSource {
            override val length = bytes.size.toLong()
            override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
            }
            override fun close() = Unit
        }
        val entry = LowSpaceRarFormat.parse(source, LowSpaceLimits()).entries.single()
        val output = java.io.ByteArrayOutputStream()
        LowSpaceRarFormat.streamSeekable(source, entry, "molt-test".toByteArray(), {}, output::write)
        assertEquals("hello world", output.toString(Charsets.UTF_8.name()))
    }

    @Test fun rejectsSolidUnsaltedSplitAndMalformedLayoutsBeforeAnyCut() {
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
            this[44] = 14 // unsupported unpacker version, not the now-supported 2.0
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

    @Test fun extractsEncryptedRar70WithVisibleNames() {
        // Generated using rars::Builder with ArchiveVersion::Rar70.
        val bytes = (
            "526172211a070100c51a3332030100004abab3581103061c041c00278cc66900000452415253726172732f302e31" +
            "332e330a6d61726b65722d736368656d613d310ab0670c5d4b0203312004800b203ccbf85d8003000a7365637265" +
            "742e747874300100030f3267d745f0fe5e1cde75c30e394a54068e7afc8d9a0c70af475904a4fb8c03664994236f" +
            "bb28445282c559ffce0dc97faba5da542cc4853431b9d797c5c754e529ac088873b9f160396f016619b23a350305" +
            "0000"
        ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val file = tmp.newFile("v7.rar").apply { writeBytes(bytes) }
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        if (!LowSpaceRustBridge.isAvailable()) {
            assertFalse(engine.inspect(file, dest).eligible)
            return
        }
        assertTrue(engine.inspect(file, dest).requiresPassword)
        val result = engine.run(file, dest, password = "molt-test".toCharArray())
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertEquals("hello world".repeat(128), File(dest, "secret.txt").readText())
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

    @Test fun verifiesRar5HashOnlyMembersAndRejectsBadExtrasBeforeWriting() {
        // Uncompressed "abc", BLAKE2sp from the public reference vector. No file CRC32.
        val digest = "70f75b58f1fecab821db43c88ad84edde5a52600616cd22517b7bb14d440a7d5"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val hashField = byteArrayOf(34, 2, 0) + digest
        fun archive(extra: ByteArray, text: String = "abc"): ByteArray {
            val fields = byteArrayOf(2, 3, extra.size.toByte(), 3, 0, 3, 32, 0, 0, 1, 120) + extra
            val header = byteArrayOf(fields.size.toByte()) + fields
            val crc = CRC32().apply { update(header) }.value
            return rar5.copyOf(16) + ByteArray(4) { (crc ushr (it * 8)).toByte() } +
                header + text.toByteArray() + LowSpaceRar5.endHeader
        }
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val source = tmp.newFile("hash.cbr")
        val dest = tmp.newFolder()
        val bad = listOf(
            archive(byteArrayOf()), archive(byteArrayOf(2, 2, 0)),
            archive(hashField + hashField), archive(hashField.clone().apply { this[2] = 1 }),
            archive(hashField + byteArrayOf(4, 1, 0, 0, 15)), archive(hashField, "abd")
        )
        for (bytes in bad) {
            source.writeBytes(bytes)
            val result = engine.run(source, dest)
            assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
            assertArrayEquals(bytes, source.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
        }
        source.writeBytes(archive(hashField))
        if (!LowSpaceRustBridge.isAvailable()) {
            assertFalse(engine.inspect(source, dest).eligible)
            return
        }
        val result = engine.run(source, dest, false)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertEquals("abc", File(dest, "x").readText())
        assertArrayEquals(rar5.copyOf(16) + LowSpaceRar5.endHeader, source.readBytes())
    }

    @Test fun streamsLargeRarOutputThroughStagingAndKeepsSourceOnCancellationOrCorruption() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val payload = tmp.newFile("bulk.bin")
        val rng = java.util.Random(41)
        payload.outputStream().use { out ->
            val chunk = ByteArray(4096)
            repeat(288) { rng.nextBytes(chunk); repeat(8) { out.write(chunk) } }
        }
        val archive = File(tmp.root, "bulk.rar")
        assertEquals(0, com.kerneldroid.karchiver.data.RustBridge.compress(7711, arrayOf(payload.path), archive.path, 3))
        val original = archive.readBytes()
        assertTrue(original.size.toLong() < LowSpaceRarFormat.MAX_CODEC_BYTES)
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val dest = tmp.newFolder()
        val entry = LowSpaceRar5.parse(object : RandomAccessSource {
            override val length = original.size.toLong()
            override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                original.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
            }
            override fun close() = Unit
        }, LowSpaceLimits()).entries.single()
        assertTrue(entry.rar5Encoded && !entry.encrypted && entry.size > LowSpaceRarFormat.MAX_CODEC_BYTES)
        var pause = false
        val interrupted = engine.run(archive, dest, false, onProgress = {
            if (it.phase == LowSpacePhase.EXTRACTING && it.bytesDone > 0) pause = true
        }, isCancelled = { pause })
        assertTrue(interrupted.toString(), interrupted is LowSpaceRunResult.Paused)
        assertArrayEquals(original, archive.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
        val bad = original.clone().apply { this[entry.dataOffset.toInt()] = (this[entry.dataOffset.toInt()].toInt() xor 0xff).toByte() }
        archive.writeBytes(bad)
        assertTrue(engine.run(archive, dest) is LowSpaceRunResult.Failed)
        assertArrayEquals(bad, archive.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
        archive.writeBytes(original)
        val result = engine.run(archive, dest, false)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertArrayEquals(payload.readBytes(), File(dest, payload.name).readBytes())
        assertArrayEquals(rar5.copyOf(16) + LowSpaceRar5.endHeader, archive.readBytes())
    }

    @Test fun streamsRar5WithMoreThanEightMiBPackedIncludingEncryptedFiles() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val payload = tmp.newFile("large.bin")
        val rng = java.util.Random(71)
        payload.outputStream().use { out ->
            val chunk = ByteArray(4 * 1024)
            repeat(2304) { rng.nextBytes(chunk); repeat(2) { out.write(chunk) } }
        }
        val expected = payload.readBytes()
        val key = "verified fixture".toByteArray()
        val native = com.kerneldroid.karchiver.data.RustBridge
        for (encrypted in listOf(false, true)) {
            val archive = File(tmp.root, "large-$encrypted.rar")
            val paths = arrayOf(payload.path)
            val code = if (encrypted) native.compressWithPasswordOptions(7760, paths, archive.path, 3, key, false)
                else native.compress(7761, paths, archive.path, 3)
            assertEquals(native.CODE_OK, code)
            val original = archive.readBytes()
            val source = object : RandomAccessSource {
                override val length = original.size.toLong()
                override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                    assertTrue("Unbounded source transfer of $count bytes", count <= 64 * 1024)
                    original.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
                }
                override fun close() = Unit
            }
            val entry = LowSpaceRar5.parse(source, LowSpaceLimits()).entries.single()
            assertTrue("fixture native", entry.rar5Encoded)
            assertTrue("fixture packed size", entry.memberEndOffset - entry.dataOffset > LowSpaceRarFormat.MAX_CODEC_BYTES)
            assertEquals(encrypted, entry.encrypted)
            var written = 0
            LowSpaceRarFormat.streamSeekable(source, entry, if (encrypted) key else null, {}) { bytes, offset, count ->
                assertTrue("Unbounded output transfer", count <= 64 * 1024)
                assertArrayEquals(expected.copyOfRange(written, written + count), bytes.copyOfRange(offset, offset + count))
                written += count
            }
            assertEquals(expected.size, written)
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            assertTrue(engine.inspect(archive, dest).eligible)
            if (encrypted) {
                val failure = engine.run(archive, dest, password = "bad".toCharArray()) as LowSpaceRunResult.Failed
                assertEquals(LowSpaceFailure.WRONG_PASSWORD, failure.failure)
                assertArrayEquals(original, archive.readBytes())
                assertTrue(dest.listFiles()!!.isEmpty())
            }
            val damaged = original.clone().apply {
                this[entry.dataOffset.toInt() + 16] = (this[entry.dataOffset.toInt() + 16].toInt() xor 0x80).toByte()
            }
            archive.writeBytes(damaged)
            val password = if (encrypted) String(key).toCharArray() else null
            assertTrue(engine.run(archive, dest, password = password) is LowSpaceRunResult.Failed)
            assertArrayEquals(damaged, archive.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
            archive.writeBytes(original)
            val result = engine.run(archive, dest, false, password = if (encrypted) String(key).toCharArray() else null)
            assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
            assertArrayEquals(expected, File(dest, payload.name).readBytes())
        }
    }

    @Test fun solidRar5ReplaysEarlierHistoryAndKeepsCompleteVerifiedPrefix() {
        // Produced with rars 0.13.3 Builder::solid(true), independent first stream,
        // then two physical members that depend on earlier dictionary history.
        val bytes = (
            "526172211a070100dcde5e35030100044abab3581103061c041c00278cc66900000452415253726172732f302e31" +
            "332e330a6d61726b65722d736368656d613d310afdffc74a1502023404982a20794072c78003000666302e747874" +
            "c4af31330323fa33def1476b2d0c04828910fff0bd1d7b3ea9a4f817cc3d1d5bb8fc108a3020e5d1286a1d525a76" +
            "d675fff7ef90b22ca7851502021304982a20794072c7c003000666312e747874c58f1031fe32bfdb5233e4a9b202" +
            "8cbbffb458625607c21502021304982a20794072c7c003000666322e747874c58f1031fe32bfdb5233e4a9b2028c" +
            "bbffb45819b23a3503050000"
        ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val expected = "identical data across solid members\n".repeat(150)
        val source = object : RandomAccessSource {
            override val length = bytes.size.toLong()
            override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
            }
            override fun close() = Unit
        }
        val entries = LowSpaceRar5.parse(source, LowSpaceLimits()).entries
        assertEquals(listOf(-1, 1, 2), entries.map { it.rar5ReplayIndex })
        val archive = tmp.newFile("solid.rar")
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        // Damage the first packed member. Later streams depend on its history;
        // not one byte of the archive should be reclaimed.
        val bad = bytes.clone().apply { this[entries.first().dataOffset.toInt()] = 0 }
        archive.writeBytes(bad)
        val failed = engine.run(archive, dest)
        assertTrue(failed.toString(), failed is LowSpaceRunResult.Failed)
        assertArrayEquals(bad, archive.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
        // The same physical prefix is what remains after a successful suffix cut.
        // Check independently that it retains the earlier solid member's history.
        val prefix = bytes.copyOf(entries.last().memberStartOffset.toInt()) + LowSpaceRar5.endHeader
        archive.writeBytes(prefix)
        assertEquals(2, engine.inspect(archive, dest).fileCount)
        assertTrue(engine.run(archive, dest, false) is LowSpaceRunResult.Completed)
        assertEquals(expected, File(dest, "f0.txt").readText())
        assertEquals(expected, File(dest, "f1.txt").readText())
        assertArrayEquals(bytes.copyOf(16) + LowSpaceRar5.endHeader, archive.readBytes())
        val fullDest = tmp.newFolder()
        val fullEngine = LowSpaceZipEngine(tmp.newFolder())
        archive.writeBytes(bytes)
        assertTrue(fullEngine.run(archive, fullDest, false) is LowSpaceRunResult.Completed)
        for (i in 0..2) assertEquals(expected, File(fullDest, "f$i.txt").readText())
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
        val checksum = CRC32().apply { update(this@updateFileHeaderCrc, 22, this@updateFileHeaderCrc[25].toInt() - 2) }.value
        this[20] = checksum.toByte()
        this[21] = (checksum shr 8).toByte()
    }
}
