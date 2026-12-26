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

    @Test fun acceptsLossyAnsiPlaceholdersOnlyForAnAuthoritativeSafeUnicodeName() {
        fun archive(legacy: String, unicode: String): ByteArray {
            val wide = unicode.chunked(4).fold(byteArrayOf()) { out, chars ->
                out + byteArrayOf(0xaa.toByte()) + chars.toByteArray(Charsets.UTF_16LE)
            }
            val name = legacy.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0,0) + wide
            val h = sample.copyOfRange(20,52) + name
            h[4] = (h[4].toInt() or 2).toByte() // Unicode header.
            h[5] = h.size.toByte()
            h[6] = (h.size ushr 8).toByte()
            h[26] = name.size.toByte()
            h[27] = (name.size ushr 8).toByte()
            val crc = CRC32().apply { update(h,2,h.size-2) }.value
            h[0] = crc.toByte()
            h[1] = (crc ushr 8).toByte()
            return sample.copyOf(20) + h + "hello".toByteArray() + LowSpaceRarFormat.endHeader
        }
        val source = tmp.newFile()
        val dest = tmp.newFolder()
        val e = LowSpaceZipEngine(tmp.newFolder())
        for ((ansi,unicode) in listOf("../2??.txt" to "2中文.txt", "C:\\2??.txt" to "2中文.txt",
            "2??.txt" to "../2中文.txt", "2??.txt" to "literal?.txt",
            "2??.txt" to "ascii.txt", "??/safe.txt" to "ascii/中文.txt",
            "2??.txt" to "folder/中文.txt")) {
            val bad = archive(ansi,unicode)
            source.writeBytes(bad)
            assertFalse(e.inspect(source,dest).eligible)
            assertTrue(e.run(source,dest) is LowSpaceRunResult.Failed)
            assertArrayEquals(bad,source.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
        }
        source.writeBytes(archive("2??.txt","2中文.txt"))
        assertTrue(e.inspect(source,dest).eligible)
        assertTrue(e.run(source,dest,false) is LowSpaceRunResult.Completed)
        assertEquals("hello",File(dest,"2中文.txt").readText())
        assertFalse(File(dest,"2??.txt").exists())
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

    /** Independently framed service over the same compressed literal payload
     * used by our ordinary file decoder regression. Archive comments are not outputs. */
    private fun comment4(plain: ByteArray = "hello".toByteArray(), compressed: Boolean = false): ByteArray {
        val packed = if (compressed) "08ccc00000000000000c9b5837142bffbadb8a1f8190"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray() else plain
        val h = ByteArray(35)
        h[2] = 0x7a
        h[4] = 0x80.toByte()
        h[5] = 35
        fun word(at: Int, value: Long) { repeat(4) { h[at + it] = (value ushr (it * 8)).toByte() } }
        word(7, packed.size.toLong())
        word(11, plain.size.toLong())
        h[15] = 2
        word(16, CRC32().apply { update(plain) }.value)
        h[24] = 29
        h[25] = if (compressed) 0x33 else 0x30
        h[26] = 3
        "CMT".toByteArray().copyInto(h, 32)
        val crc = CRC32().apply { update(h, 2, h.size - 2) }.value
        h[0] = crc.toByte()
        h[1] = (crc ushr 8).toByte()
        return h + packed
    }

    @Test fun leavesLegacyCommentIntactInsteadOfDeletingMetadataOnlyArchive() {
        for (compressed in listOf(false, true)) {
            if (compressed && !LowSpaceRustBridge.isAvailable()) continue
            val prefix = sample.copyOf(20) + comment4(compressed = compressed)
            val full = prefix + sample.copyOfRange(20, sample.size)
            val archive = tmp.newFile().apply { writeBytes(full) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            val plan = engine.inspect(archive, dest)
            assertTrue(plan.toString(), plan.eligible)
            assertEquals(2, plan.fileCount)
            val result = engine.run(archive, dest, true)
            assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
            assertFalse((result as LowSpaceRunResult.Completed).deletedEmptyZip)
            assertArrayEquals(prefix + LowSpaceRarFormat.endHeader, archive.readBytes())
            assertEquals("hello", File(dest, "a.txt").readText())
            assertEquals("world", File(dest, "b.txt").readText())
            assertFalse(File(dest, "CMT").exists())
        }
    }

    @Test fun legacyCommentSurvivesCrashAndChangedValidCommentBlocksRecovery() {
        for (action in listOf("resume", "rollback", "tamper")) {
            val prefix = sample.copyOf(20) + comment4()
            val full = prefix + sample.copyOfRange(20, sample.size)
            val dest = tmp.newFolder()
            val source = File(tmp.root, "comment-$action.rar")
            val journal = tmp.newFolder()
            val access = object : LowSpaceArchiveAccess {
                var raw = full.clone()
                var interrupt = true
                override val archive = source
                override val inode = 123L
                override val device = (java.nio.file.Files.getAttribute(dest.toPath(), "unix:dev") as Number).toLong()
                override val identity = "metadata:$device:$inode"
                override val length get() = raw.size.toLong()
                override fun verifyNamedSource() = true
                override fun close() = Unit
                override fun sync() = Unit
                override fun truncate(newLength: Long) { raw = raw.copyOf(newLength.toInt()) }
                override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                    raw.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
                }
                override fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int) {
                    val n = if (interrupt) minOf(3, count) else count
                    buffer.copyInto(raw, offset.toInt(), srcOffset, srcOffset + n)
                    if (interrupt) {
                        interrupt = false
                        throw java.io.IOException("Injected partial trailer write")
                    }
                }
            }
            val e = LowSpaceZipEngine(journal, archiveAccess = access)
            assertTrue(e.run(source, dest, true) is LowSpaceRunResult.Failed)
            assertFalse(access.interrupt)
            val restart = LowSpaceZipEngine(journal, archiveAccess = access)
            when (action) {
                "rollback" -> {
                    assertEquals(LowSpaceRecoveryResult.RolledBack, restart.rollbackPendingCut(source,dest))
                    assertArrayEquals(full, access.raw)
                }
                "resume" -> {
                    assertTrue(restart.resumePendingJob(expectedArchive=source,expectedDestination=dest) is LowSpaceRunResult.Completed)
                    assertArrayEquals(prefix + LowSpaceRarFormat.endHeader, access.raw)
                }
                else -> {
                    // A different, CRC-valid comment of the same length.
                    comment4("world".toByteArray()).copyInto(access.raw, 20)
                    val before = access.raw.clone()
                    assertTrue(restart.resumePendingJob(expectedArchive=source,expectedDestination=dest) is LowSpaceRunResult.Failed)
                    assertArrayEquals(before, access.raw)
                }
            }
            assertEquals("hello", File(dest, "a.txt").readText())
            assertEquals("world", File(dest, "b.txt").readText())
        }
    }

    @Test fun rejectsInvalidLegacyCommentsAndUnboundServicesWithoutWrites() {
        val cmt = comment4()
        val body = sample.copyOfRange(20, sample.size)
        val invalidPayload = cmt.clone().apply { this[lastIndex] = 55 }
        val archive = tmp.newFile()
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        for (full in listOf(
            sample.copyOf(20) + invalidPayload + body,
            sample.copyOf(20) + cmt + cmt + body,
            sample.copyOf(sample.size - 7) + cmt + LowSpaceRarFormat.endHeader,
            sample.copyOf(20) + comment4(ByteArray(65537)) + body
        )) {
            archive.writeBytes(full)
            assertFalse(engine.inspect(archive,dest).eligible)
            assertTrue(engine.run(archive,dest) is LowSpaceRunResult.Failed)
            assertArrayEquals(full, archive.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
        }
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

    @Test fun interruptedVisibleRarRequiresCurrentPasswordEvenForFinalCut() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        for (rollback in listOf(false, true)) {
            val archive = File(tmp.root, "protected-interrupted-$rollback.rar")
            val dest = tmp.newFolder()
            val journal = tmp.newFolder()
            val access = object : LowSpaceArchiveAccess {
                var bytes = protectedRar5.clone()
                var interrupt = true
                override val archive = archive
                override val device = (java.nio.file.Files.getAttribute(dest.toPath(),"unix:dev") as Number).toLong()
                override val inode = 123L
                override val identity = "protected:$device:$inode"
                override val length get() = bytes.size.toLong()
                override fun verifyNamedSource() = true
                override fun close() = Unit
                override fun sync() = Unit
                override fun truncate(newLength: Long) { bytes = bytes.copyOf(newLength.toInt()) }
                override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                    bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt()+count)
                }
                override fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int) {
                    val n = if (interrupt) minOf(3,count) else count
                    buffer.copyInto(bytes, offset.toInt(), srcOffset, srcOffset+n)
                    if (interrupt) {
                        interrupt = false
                        throw java.io.IOException("Interrupted before committed cut")
                    }
                }
            }
            val engine = LowSpaceZipEngine(journal, archiveAccess = access)
            val failed = engine.run(archive,dest,false,password="molt-check".toCharArray())
            assertTrue(failed.toString(), failed is LowSpaceRunResult.Failed)
            val pending = checkNotNull(engine.loadPendingJob())
            assertEquals(0,pending.remainingEntries)
            // Both plaintext outputs already exist, but the original encrypted
            // source is still physically reversible. A wrong credential cannot
            // authorize any additional destructive write.
            val before = access.bytes.clone()
            val reopened = LowSpaceZipEngine(journal, archiveAccess = access)
            for (bad in listOf(null, "wrong")) {
                val denied = reopened.resumePendingJob(expectedArchive=archive,expectedDestination=dest,
                    password=bad?.toCharArray()) as LowSpaceRunResult.Failed
                assertEquals(if (bad == null) LowSpaceFailure.PASSWORD_REQUIRED else LowSpaceFailure.WRONG_PASSWORD,
                    denied.failure)
                assertArrayEquals(before, access.bytes)
                assertEquals(pending.journalGeneration, reopened.loadPendingJob()?.journalGeneration)
                assertEquals("abc", File(dest,"a.txt").readText())
            }
            if (rollback) {
                assertEquals(LowSpaceRecoveryResult.RolledBack,reopened.rollbackPendingCut(archive,dest))
                assertArrayEquals(protectedRar5,access.bytes)
            } else {
                val done = reopened.resumePendingJob(expectedArchive=archive,expectedDestination=dest,
                    password="molt-check".toCharArray())
                assertTrue(done.toString(),done is LowSpaceRunResult.Completed)
                assertArrayEquals(protectedRar5.copyOf(16) + LowSpaceRar5.endHeader,access.bytes)
            }
        }
    }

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

    @Test fun solidLegacyRarReplaysDependentRecordsWithVisibleEncryptedDirectories() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        // rars 0.13.3 Rar40 solid, one visible directory, first independent file,
        // and two real dictionary-dependent streams (also a salted variant).
        val plain = (
            "526172211a07003bd07308000d0000000000000069757a00c024001c0000001c00000000278cc669000000001d3004" +
            "000000000052415253726172732f302e31332e330a6d61726b65722d736368656d613d310ac74c74e0802300000000" +
            "00000000000000000000000000001d30030010000000646972319d7420802a003900000008160000004c21ea530000" +
            "00001d330a00200000006469722f66302e747874a71864036b8d23047b244b8b16cb510d326ffaba8dc56a3b8e45fb" +
            "86e0afae69bcb350c2e6d2a5e5d858479604203889fe2527090086a265304ad77430802a000900000008160000004c" +
            "21ea53000000001d330a00200000006469722f66312e74787487a8e48c9ee8b201d8ec767430802a00070000000816" +
            "0000004c21ea53000000001d330a00200000006469722f66322e7478748700022d0a3000c43d7b00400700"
        ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val protected = (
            "526172211a07003bd07308000d0000000000000069757a00c024001c0000001c00000000278cc669000000001d3004" +
            "000000000052415253726172732f302e31332e330a6d61726b65722d736368656d613d310ae4f474e4842b00000000" +
            "00000000000000000000000000001d300300100000006469721065ab60808c3bf90d16742484320040000000081600" +
            "00004c21ea53000000001d330a00200000006469722f66302e7478741065ab60808c3bf9ccdf824337a5622624a699" +
            "0bc03140e81fabb7ed2fdb2fda5339dc7c32a51d0837966375ec7398c6d67641e1817d06e56d71d21d43ba00d31923" +
            "17312eda4c8ab0fe74348432001000000008160000004c21ea53000000001d330a00200000006469722f66312e7478" +
            "741065ab60808c3bf93e9c9d7eacdd6da12383adb2b99ecefc7e9274348432001000000008160000004c21ea530000" +
            "00001d330a00200000006469722f66322e7478741065ab60808c3bf96c985ab139487760957aa2cb4280566bc43d7b" +
            "00400700"
        ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val expected = "dependent legacy data through solid dictionary\n".repeat(120)
        for (encrypted in listOf(false, true)) {
            val bytes = if (encrypted) protected else plain
            val layout = LowSpaceRarFormat.parse(object : RandomAccessSource {
                override val length = bytes.size.toLong()
                override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                    bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
                }
                override fun close() = Unit
            }, LowSpaceLimits())
            assertEquals(listOf(-1, -1, 1, 2), layout.entries.map { it.rarReplayIndex })
            assertTrue(layout.entries.first().isDirectory)
            assertFalse(layout.entries.first().encrypted) // Visible, zero-length directory metadata.
            val archive = tmp.newFile("solid4-$encrypted.rar").apply { writeBytes(bytes) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            val plan = engine.inspect(archive, dest)
            assertTrue(plan.toString(), plan.eligible)
            assertEquals(encrypted, plan.requiresPassword)
            val password = if (encrypted) "legacy-solid".toCharArray() else null
            if (encrypted) {
                val failed = engine.run(archive, dest, password = "wrong".toCharArray()) as LowSpaceRunResult.Failed
                assertEquals(LowSpaceFailure.WRONG_PASSWORD, failed.failure)
                assertArrayEquals(bytes, archive.readBytes())
                assertTrue(dest.listFiles()!!.isEmpty())
            }

            // Same-length mutation of the first packed file must invalidate
            // dependent suffix decoding, so no member may be reclaimed.
            val bad = bytes.clone().apply {
                val at = layout.entries[1].dataOffset.toInt()
                this[at] = (this[at].toInt() xor 0xff).toByte()
            }
            archive.writeBytes(bad)
            val result = engine.run(archive, dest, password = password?.clone())
            assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
            assertArrayEquals(bad, archive.readBytes())
            assertFalse(File(dest, "dir/f2.txt").exists())

            // A complete prefix of a solid archive is independently valid.
            val residual = bytes.copyOf(layout.entries.last().memberStartOffset.toInt()) + LowSpaceRarFormat.endHeader
            archive.writeBytes(residual)
            assertEquals(2, engine.inspect(archive, dest).fileCount)
            val resumed = engine.run(archive, dest, false, password = password?.clone())
            assertTrue(resumed.toString(), resumed is LowSpaceRunResult.Completed)
            for (i in 0..1) assertEquals(expected, File(dest, "dir/f$i.txt").readText())
            assertArrayEquals(bytes.copyOf(20) + LowSpaceRarFormat.endHeader, archive.readBytes())
            if (encrypted) {
                // If only an already-visible directory header remains after
                // a previous cut, it has no ciphertext and no password proof.
                val dirOnly = bytes.copyOf(layout.entries.first().memberEndOffset.toInt()) + LowSpaceRarFormat.endHeader
                archive.writeBytes(dirOnly)
                val directoryDest = tmp.newFolder()
                val directoryEngine = LowSpaceZipEngine(tmp.newFolder())
                assertTrue(directoryEngine.inspect(archive, directoryDest).eligible)
                assertFalse(directoryEngine.inspect(archive, directoryDest).requiresPassword)
                val completed = directoryEngine.run(archive, directoryDest, false)
                assertTrue(completed.toString(), completed is LowSpaceRunResult.Completed)
                assertTrue(File(directoryDest, "dir").isDirectory)
            }

        }

        // Recompute main CRC to prove the admission rejects inconsistent
        // dependency flags rather than only seeing a corrupt checksum.
        val badMain = plain.clone()
        badMain[10] = 0
        val mainCrc = CRC32().apply { update(badMain, 9, 11) }.value
        badMain[7] = mainCrc.toByte()
        badMain[8] = (mainCrc ushr 8).toByte()
        val rejected = tmp.newFile("solid4-bad-main.rar").apply { writeBytes(badMain) }
        val untouched = tmp.newFolder()
        val rejectEngine = LowSpaceZipEngine(tmp.newFolder())
        assertFalse(rejectEngine.inspect(rejected, untouched).eligible)
        assertTrue(rejectEngine.run(rejected, untouched) is LowSpaceRunResult.Failed)
        assertArrayEquals(badMain, rejected.readBytes())
        assertTrue(untouched.listFiles()!!.isEmpty())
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
        assertEquals(listOf(-1, 1, 2), entries.map { it.rarReplayIndex })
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

        // Same native solid streams, but with a writer-reserved locator in the real main header.
        val mainData = byteArrayOf(10, 1, 5, 6, 4, 5, 1, 1, -128, -128, 0)
        val mainCrc = CRC32().apply { update(mainData) }.value
        val extended = bytes.copyOf(8) + ByteArray(4) { (mainCrc ushr (it * 8)).toByte() } + mainData
        archive.writeBytes(extended + bytes.copyOfRange(16, bytes.size))
        val extendedDest = tmp.newFolder()
        val result = fullEngine.run(archive, extendedDest, false)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        for (i in 0..2) assertEquals(expected, File(extendedDest, "f$i.txt").readText())
        assertArrayEquals(extended + LowSpaceRar5.endHeader, archive.readBytes())
    }

    @Test fun replaysOnlyTheNecessarySolidChainAcrossMoreThanSixtyFourTotalMembers() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        // Two independently started rars solid groups, 40 files each, with
        // distinct names and dictionary content. Gzip wraps fixture bytes only.
        fun fixture(text: String): ByteArray = java.util.zip.GZIPInputStream(
            java.io.ByteArrayInputStream(java.util.Base64.getDecoder().decode(text))
        ).use { it.readBytes() }
        val rar4A = fixture(
            "H4sIAAAAAAACA4XMXUhTcRQA8L+5ubna2rLVmtOuzo9Imvfu3t3dpZYrkFSCsSYWFGy0DbUJdTejFDKJOoGm1EOJJdhDuUI" +
            "wH4qCsoiQoIcyR0IriwwdFjZNCcqguZ7HOXA+4PzOcXrEPL2MlL0JyomS/I/GllbyrIAYEuNqkuKuscbVnkNLknun3XlA9I" +
            "jBUtrEsCZW0ewRj/nEHcGjDb5mTwWj6KFC1FkjERI0lp4oDYLyavKeTSdUontoelAnxrv5viW/vfPCzuXxy9amIePH+yt9w" +
            "YW7au5E77eJfIovfdW5q94V6G13VM6+Ha3h3p8pJP0LITrxOjP1awbGY0Ml14+Uf+6oSlpZamsGktamjxNFZ1JmpJYsEM2k" +
            "3n8nF4MckOraDu9uEwYtQB6dNJDz7RjkIa2BdhNuXxJKU0MrrHFsXbxVhzkB0r3XbrM+zNlAcuOv6d13xDE0SJekTZUfMMe" +
            "ArM798vclzJlBPp5VFXiCORYUZQOh19swx8HaYY36kA5zFlDWB/ZOV2OOB9XNRaHlNOassP7nbP1XL+YE0NgP7hFdmLPBhr" +
            "Dqj/Yp4sw0bFTNac71YI4BrVursk1hzgybBiLh4XnMsaDLW3m4rg1zHGxRS6i+WsxZQJ9hO07pMceDfvrwvQfbMWeF7Inl3" +
            "mIr5gQwzHSpR2SYs0HOTPSxqxtxLA25X0bkz0cxxwAV8UtO/cCcGfIGx2LznzDHQn57ZmR/DeY4MLocrdFWzFmgYHP5RU8J" +
            "5ngoiMojv7IxZ4XCK1Nz/gzMCVAUTpPHeczZoGgyS/qioo1Uysg/Af6fitgGAAA="
        )
        val rar4B = fixture(
            "H4sIAAAAAAACA4XMW0yScRQA8D9egmhqkjlAMBTCzSZ9Hx9XG0t09pCtB6rNrLWgaFJQAcYsH3KZnKZ223xIe3I5W8JyNi3" +
            "dcl3GtLItzNQWQ3io5IGKdVu8WEjP7JztXLbzO8dkdpUJ2WRH0M0heeR/2M5dIE9lRJQa15JU9Ezb1rqYyknvTUbTPpfZ5d" +
            "5OKWhGwXAdZtcpq6vKfazZ6jAbaG5gU4ukXUr0KRrLTpWLI9K96Xsmm0hS3UJRd/muxDVN/88Txm5v9a+5m9qTfmn4YYP/f" +
            "K3oqDF8vc0zb62fyRLdCHWwIpf6nhm8CfHUsmCJkNmdLVTq9/rMv2mYi/m33Rl3qpaupC07s1UCYXUPtJLD9Wm5LrNkgPBq" +
            "X0X/BjGoArJ7bvG9LYpBNZDHjiEyP4pBDbDsyTixeNMwNzPUQtaB2P0ftzGng2w757fVhzk95Ax+HW4vRxxNQe7qFk8xD3M" +
            "0sI+8bfTXYU4JnA+h/Go35hjg7lrh933GnAo2TB5MFCxiTg15FnnHOGBOA/n+e3bpI8xpoWB1OvBgGHM6KGzoeiPrx5weeK" +
            "O94Ton4pQUFAmENQtGzNGwufnWxJmNmFNCsa8xlpRgjgF+5enBpnHMqUAgmC163Yk5NQjzW+Oed5jTgDD+XRb9iDktlIQUQ" +
            "WcSczoQfXEcX3mJOT2Ivz3Zn1WDOIaC0tjkWO9ZzNEgCU01Kcowp4SykRnTRCHmGCjvrNhTchlzKpAe4nddHcOcGmSlVZXa" +
            "T5jTgCwS6BlYwJwWtva38qgXmNOB3NcbGfqDOT3Iw8vPA4Y2UsMm/wB/JjY52QYAAA=="
        )
        val rar5A = fixture(
            "H4sIAAAAAAACA2XQT0hTAQDH8bf3nkk6qaQIbYYKpVLT9/a2qaMlRVJmmW7FSmT0thazlOqtCCqbJzvoIVZbp5gQOrBbBlE" +
            "H6ZCLLGTQYZcQJjSlPIRkhv2xCLr8fvcP38PXoxtV5YUm4cOc3yGZBPnoi8nTW6QNFtki1IykewVB9hzweA3diDQo9apWrx" +
            "X168bFkGGNBMOhft2tFrW3dSdLRdElLxZWhptKEoOSIOmKkn7cqMn2lnvWxT2DW70zs6cOTcTqlnMLX7KfVgOJ6bWTffPly" +
            "Yd3nrVk3ENRNV+yZBszP5Is7ivjXfe31/wNbvoffPkvqKbvmk2/q6Pr3+O+C8ejzs/TO6dY2UANrJS9YaWBmjs74GNlB3Wk" +
            "80YlKweoZVPkOSsnqHPq1VlWjaBW9r71s2oCFbS8q2PVDGooXtxGSlVAbR4z72eF7ye+FqRY4ft9r8QMK3yf7DrfwQrfb9T" +
            "1Zlb4flIJj7LC97uES1lW+P5pReYwK3xfbc0qrPB9a3p3gJQN37//VrWNFb7vTdWOsML36w8afrDC9z1ie4gVvp+xHStlhe" +
            "8vB1uHWeH7vPfgT1b4/nrHrz5W+D53e20HK3wvr7pvktLwfey1y8wK39cmtDgrfD81bp9nhe8rtM5brPD9sOQrZoXvVY8/x" +
            "grfpwJnPrLC985o/horfD96IieywvdlT1wOqUAQ/gAWTmfLZQYAAA=="
        )
        val rar5B = fixture(
            "H4sIAAAAAAACA2XQXUhTcQCG8f88R5fD5ZSINKtlRIm17ex41DqzsBJCstikElzaLLEVW3Ikikq3AvWiom/KgqRuSu0LJaU" +
            "uSoqsVl1EXxeN6KIvKSLqwpXRiqCb973/8Vw8voAxM9dsEvHXdZpkEnLljYGaLCktT84Tc/aPBIWQfeW+aiNgtDhdDkV1qJ" +
            "ZQwNjSaMxv2bCpMRQoUyx3bKkTslNSdPmj2R65MmtlVBJSg8s1fK5UlYucR/VHhVelgj3x9uxJh1e1pyUPtF4eOzZ0YrS6t" +
            "iG323/Q0Xb2pf3Wju/WyN6ecm90sGRqMLrcb5/+t5j5vzj8r6iMHMow/c6PJBPH126uihR/sxZ0snKD2ljm+MpKBXXvQmWY" +
            "VREo78mqHFYaqE8PlkVZFYNq/bF0jFUJqM9vfzWxKgW189m4jdUCUN3rPM2kFBeo9JBuZoXvBzzuM6zw/ewMbZQVvu/o8m5" +
            "nhe9tPWsEK3zfm6jvYoXvPfdrvrDC95eef2hjhe/1d2/SWeF7/8SsWlJufB9bNHkeK3zfvHXGNVb4/n39lNus8H1FbLefFb" +
            "5/+nNXISt8H+wz+lnh++TpbXdZ4ftwR2w1K3yfGHyczwrfT1tsWUJKxff7Mq0aK3yv1MkXWeH782HpFSt8L483VbDC90cer" +
            "nezwvdzTwX7WOH7m73hOCt87xx6soIVvr/e+UJnhe9z+hdqUqoQfwBl6dHDZgYAAA=="
        )
        fun source(bytes: ByteArray, readAt: (Long, Int) -> Unit = { _, _ -> }) = object : RandomAccessSource {
            override val length = bytes.size.toLong()
            override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                readAt(offset, count)
                bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
            }
            override fun close() = Unit
        }
        for ((legacy, groups) in listOf(true to (rar4A to rar4B), false to (rar5A to rar5B))) {
            val (a, b) = groups
            val limits = LowSpaceLimits()
            val aEntries = LowSpaceRarFormat.parse(source(a), limits).entries
            val bEntries = LowSpaceRarFormat.parse(source(b), limits).entries
            val trailer = if (legacy) LowSpaceRarFormat.endHeader else LowSpaceRar5.endHeader
            val prefix = if (legacy) LowSpaceRarFormat.PREFIX_SIZE else LowSpaceRar5.PREFIX_SIZE
            val merged = a.copyOf(aEntries.last().memberEndOffset.toInt()) +
                b.copyOfRange(bEntries.first().memberStartOffset.toInt(), bEntries.last().memberEndOffset.toInt()) + trailer
            val layout = LowSpaceRarFormat.parse(source(merged), limits).entries
            assertEquals(80, layout.size)
            assertEquals(-1, layout[40].rarReplayIndex)
            assertEquals(39, layout.last().rarReplayIndex)
            assertEquals(layout[40].memberStartOffset, layout.last().rarReplayStart)
            assertEquals(layout.drop(40).sumOf { it.size }, layout.last().rarReplayBytes)

            // A direct replay of the final member is forbidden from reading
            // packed bytes in the unrelated first chain.
            val data = java.io.ByteArrayOutputStream()
            LowSpaceRarFormat.streamSeekable(source(merged) { offset, count ->
                assertTrue("Unrelated solid history was read",
                    offset + count <= prefix || offset >= layout[40].memberStartOffset)
            }, layout.last(), null, {}, data::write)
            assertEquals("separate solid group b, dictionary dependent data\n".repeat(20),
                data.toString(Charsets.UTF_8.name()))

            val archive = tmp.newFile("two-chains-$legacy.rar").apply { writeBytes(merged) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            assertEquals(80, engine.inspect(archive, dest).fileCount)
            val result = engine.run(archive, dest, false)
            assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
            for (tag in listOf("a", "b")) for (member in 0..39) {
                val name = tag + member.toString().padStart(2, '0')
                assertEquals("separate solid group $tag, dictionary dependent data\n".repeat(20), File(dest, name).readText())
            }
            assertArrayEquals(merged.copyOf(prefix.toInt()) + trailer, archive.readBytes())
        }
    }

    @Test fun retainsPerChainAndAggregateReplayBudgets() {
        val planner = LowSpaceRarFormat.ReplayWindow(true)
        // Prefix hashing and chain decoding stay bounded even when the archive
        // contains many independently started groups.
        planner.member(20, 21, 1L, false, false)
        repeat(63) { i -> planner.member(21L + i, 22L + i, 1L, false, true) }
        try {
            planner.member(84, 85, 1L, false, true)
            org.junit.Assert.fail("Admitted a 65-member dependency chain")
        } catch (e: LowSpaceException) {
            assertEquals(LowSpaceFailure.UNSUPPORTED_METHOD, e.failure)
        }
        assertEquals(-1, planner.member(85, 86, 1L, false, false).index)
        assertEquals(1, planner.member(86, 87, 1L, false, true).index)
        val prefixLimit = LowSpaceRarFormat.MAX_REPLAY_BYTES
        // Physical position is irrelevant; only actual retained chain size and
        // total replay work are bounded.
        planner.member(prefixLimit * 2, prefixLimit * 2 + 1, 1L, false, false)
        assertEquals(1, planner.member(prefixLimit * 2 + 1, prefixLimit * 2 + 2, 1L, false, true).index)
        planner.member(20, 21, 1L, false, false)
        try {
            planner.member(21, prefixLimit + 21, 1L, false, true)
            org.junit.Assert.fail("Admitted replay beyond actual packed chain bound")
        } catch (e: LowSpaceException) {
            assertEquals(LowSpaceFailure.UNSUPPORTED_METHOD, e.failure)
        }
        // 64 deliberately maximal synthetic replay admissions fit exactly
        // into the preserved aggregate budget; another one must fail.
        val aggregate = LowSpaceRarFormat.ReplayWindow(true)
        repeat(64) {
            aggregate.member(20, prefixLimit - 1, prefixLimit - 1, false, false)
            aggregate.member(prefixLimit - 1, prefixLimit, 1L, false, true)
        }
        aggregate.member(20, prefixLimit - 1, prefixLimit - 1, false, false)
        try {
            aggregate.member(prefixLimit - 1, prefixLimit, 1L, false, true)
            org.junit.Assert.fail("Exceeded aggregate replay budget")
        } catch (e: LowSpaceException) {
            assertEquals(LowSpaceFailure.UNSUPPORTED_METHOD, e.failure)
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
        assertTrue(engine.resumePendingJob(expectedArchive = source, expectedDestination = dest) is LowSpaceRunResult.Completed)
        assertEquals(70, dest.listFiles()!!.count { it.readText() == "abc" })
    }

    private fun ByteArray.updateFileHeaderCrc() {
        val checksum = CRC32().apply { update(this@updateFileHeaderCrc, 22, this@updateFileHeaderCrc[25].toInt() - 2) }.value
        this[20] = checksum.toByte()
        this[21] = (checksum shr 8).toByte()
    }
}
