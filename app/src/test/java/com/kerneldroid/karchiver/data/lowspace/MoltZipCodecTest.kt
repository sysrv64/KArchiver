package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

class MoltZipCodecTest {
    @get:Rule val tmp = TemporaryFolder()

    private val content = "hello".repeat(64).toByteArray()
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    // Python zipfile.LZMACompressor and lzma.compress(FORMAT_XZ); libzstd level 3.
    private val oldZstd = hex("28b52ffd6040006500002868656c6c6f010038508b16")
    private val lzma = hex("090405005d0000800000341949ee8ea9cfaeaf2e3f77ffffde080000")
    // lzma-rust2 0.26.1, raw LZMA1 writer with an explicit known size and no EOS.
    private val lzmaWithoutMarker = hex("090405005d0000040000341949db856919d3449e520000")
    // ppmd-rust 1.5.2 encoder, PPMdI order 6 / 1 MiB.
    private val ppmdRestart = hex("050067fb8354d7ad6d6f219f040000")
    private val ppmdCutoff = hex("051067fb8354d7ad6d6f219f040000")
    private val ppmdWithoutMarker = hex("050067fb8354d7ad6d27000000")
    private val xz = hex("fd377a585a000004e6d6b4460200210116000000742fe5a3e0013f000d5d00341949ee8ea9cfaeaee6000000000000006b1482b0f585da9f000129c00200000073a0eaa0b1c467fb020000000004595a")
    // Fixed block, five literals and a length-315 match (code 285 in ZIP method 9).
    // Verified with Info-ZIP 6.00, which independently supports Deflate64.
    private val deflate64 = hex("cb48cdc9c91fc5092000")

    private data class Member(
        val method: Int,
        val flags: Int,
        val packed: ByteArray,
        val rawSize: Int = 320,
        val extra: ByteArray = byteArrayOf(),
    )

    private fun archive(file: File, members: List<Member>, crc: Int = CRC32().apply { update(content) }.value.toInt()) {
        val body = ByteArrayOutputStream()
        val central = ByteArrayOutputStream()
        fun bytes(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
        for ((index, member) in members.withIndex()) {
            val name = "part-$index".toByteArray()
            val offset = body.size()
            body.write(bytes(30).putInt(0x04034b50).putShort(63).putShort(member.flags.toShort())
                .putShort(member.method.toShort()).putInt(0).putInt(crc).putInt(member.packed.size)
                .putInt(member.rawSize).putShort(name.size.toShort()).putShort(member.extra.size.toShort()).array())
            body.write(name)
            body.write(member.extra)
            body.write(member.packed)
            central.write(bytes(46).putInt(0x02014b50).putShort(63).putShort(63)
                .putShort(member.flags.toShort()).putShort(member.method.toShort()).putInt(0)
                .putInt(crc).putInt(member.packed.size).putInt(member.rawSize).putShort(name.size.toShort())
                .putShort(member.extra.size.toShort()).putShort(0).putShort(0).putShort(0).putInt(0).putInt(offset).array())
            central.write(name)
            central.write(member.extra)
        }
        val end = bytes(22).putInt(0x06054b50).putShort(0).putShort(0)
            .putShort(members.size.toShort()).putShort(members.size.toShort())
            .putInt(central.size()).putInt(body.size()).putShort(0).array()
        file.outputStream().use { out -> body.writeTo(out); central.writeTo(out); out.write(end) }
    }

    @Test fun verifiesEveryAddedZipMethodAndKeepsAUsableRemainderAcrossPause() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        val methods = listOf(Member(9, 0, deflate64), Member(14, 2, lzma), Member(14, 0, lzmaWithoutMarker), Member(95, 0, xz), Member(20, 0, oldZstd),
            Member(98, 0, ppmdRestart), Member(98, 0, ppmdCutoff))
        val members = List(MoltBatchWindow.MAX_FILES + methods.size) { methods[it % methods.size] }
        val file = tmp.newFile("mixed.zip").apply { archive(this, members) }
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        assertTrue(engine.inspect(file, dest).eligible)
        var pause = false
        val result = engine.run(file, dest, deleteEmptyZip = false, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) pause = true
        }, isCancelled = { pause })
        assertTrue(result.toString(), result is LowSpaceRunResult.Paused)
        assertEquals(methods.size, engine.inspect(file, dest).fileCount)
        for (i in methods.size until members.size) assertArrayEquals(content, File(dest, "part-$i").readBytes())
        for (i in methods.indices) assertFalse(File(dest, "part-$i").exists())
        val resumed = engine.resumePendingJob(expectedArchive = file, expectedDestination = dest)
        assertTrue(resumed.toString(), resumed is LowSpaceRunResult.Completed)
        for (i in members.indices) assertArrayEquals(content, File(dest, "part-$i").readBytes())
    }

    @Test fun validatesProtectedLzmaBeforePublishingOrReclaiming() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        // Fixed synthetic ZIP fixtures, generated from Python's native LZMA writer.
        // ZipCrypto also independently decoded by Python zipfile; AE-2 uses
        // PBKDF2/HMAC plus the cryptography library's AES counter keystream.
        val zipCrypto = hex("504b03043f0003000e00000000004c9af79828000000400100000900000070726f746563746564" +
            "e730753fb2a00d859abe04b382d01240ee85503de90b1f6d6e00313b680e1a601999d14f63f7b2d1504b01023f003f0003000e" +
            "00000000004c9af798280000004001000009000000000000000000000000000000000070726f746563746564504b050600000000" +
            "01000100370000004f0000000000")
        val aes2 = hex("504b03043f00030063000000000000000000380000004001000009000b0070726f7465637465640199070002004145030e00" +
            "000102030405060708090a0b0c0d0e0fc901b8ed84e4550ebde90d81695a51e37a509a884e249719c5483264b866d54b88c3cc33d17af4b15" +
            "04b01023f003f00030063000000000000000000380000004001000009000b00000000000000000000000000000070726f746563746564" +
            "0199070002004145030e00504b05060000000001000100420000006a0000000000")
        for ((i, original) in listOf(zipCrypto, aes2).withIndex()) {
            val file = tmp.newFile("protected-$i.zip").apply { writeBytes(original) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            assertTrue(engine.inspect(file, dest).requiresPassword)
            for (password in listOf(null, "bad".toCharArray())) {
                val result = engine.run(file, dest, password = password)
                assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
                assertEquals(if (password == null) LowSpaceFailure.PASSWORD_REQUIRED else LowSpaceFailure.WRONG_PASSWORD,
                    (result as LowSpaceRunResult.Failed).failure)
                assertArrayEquals(original, file.readBytes())
                assertTrue(dest.listFiles()!!.isEmpty())
            }
            val damaged = original.clone().apply {
                val offset = if (i == 0) 65 else 80
                this[offset] = (this[offset].toInt() xor 1).toByte()
            }
            file.writeBytes(damaged)
            assertTrue(engine.run(file, dest, password = "molt-codec".toCharArray()) is LowSpaceRunResult.Failed)
            assertArrayEquals(damaged, file.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
            file.writeBytes(original)
            val result = engine.run(file, dest, password = "molt-codec".toCharArray(), deleteEmptyZip = false)
            assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
            assertArrayEquals(content, File(dest, "protected").readBytes())
            assertEquals(22L, file.length())
        }
    }

    @Test fun rejectsTrailingTruncatedOversizedAndWrongCrcCompressedMembersBeforeAnyCut() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        val good = listOf(Member(9, 0, deflate64), Member(14, 2, lzma), Member(14, 0, lzmaWithoutMarker), Member(95, 0, xz), Member(20, 0, oldZstd),
            Member(98, 0, ppmdRestart), Member(98, 0, ppmdCutoff))
        // A well-formed XZ block header with a 64 MiB LZMA2 dictionary claim.
        val excessiveXz = xz.copyOf().apply {
            this[16] = 0x1c
            val header = copyOfRange(12, 20)
            val crc = CRC32().apply { update(header) }.value
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).putInt(20, crc.toInt())
        }
        val bad = good.flatMap { member -> listOf(
            member.copy(packed = member.packed + byteArrayOf(1)),
            member.copy(packed = member.packed.copyOf(member.packed.size - 1)),
            member.copy(rawSize = 319)
        ) } + listOf(
            Member(14, 2, lzma.copyOf().apply { this[2] = 4 }),
            Member(14, 2, lzma.copyOf().apply { this[8] = 4 }), // dictionary > 32 MiB
            Member(14, 2, lzmaWithoutMarker), // marker promised but absent
            Member(95, 0, excessiveXz),
            // PPMd decoder otherwise accepts a physical EOF as successful termination.
            Member(98, 0, ppmdWithoutMarker),
            Member(98, 0, ppmdRestart.copyOf().apply { this[0] = 0 }), // invalid order 1
            Member(98, 0, ppmdRestart.copyOf().apply { this[0] = 0xf5.toByte(); this[1] = 0x0f }),
            Member(98, 0, ppmdRestart.copyOf().apply { this[1] = 0x20 }) // unsupported freeze restoration
        )
        for ((i, member) in bad.withIndex()) {
            val file = tmp.newFile("bad-$i.zip").apply { archive(this, listOf(member)) }
            val before = file.readBytes()
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            val result = engine.run(file, dest)
            assertTrue("${member.method} variant $i: $result", result is LowSpaceRunResult.Failed)
            assertArrayEquals(before, file.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
            assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
        }
        for ((i, member) in good.withIndex()) {
            val file = tmp.newFile("crc-$i.zip").apply { archive(this, listOf(member), crc = 42) }
            val before = file.readBytes()
            val dest = tmp.newFolder()
            assertTrue(LowSpaceZipEngine(tmp.newFolder()).run(file, dest) is LowSpaceRunResult.Failed)
            assertArrayEquals(before, file.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
        }
    }

    @Test fun streamsDeflate64MaximumHistoryAndMatchAcrossJniChunks() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        val seed = ByteArray(1024) { ((it * 73) xor (it ushr 3)).toByte() }
        val packed = hex("000004fffb") + seed + hex("1beddfcfffa3ffffffff0700")
        val expected = ByteArray(65_536 + 65_538) { seed[it % seed.size] }
        val crc = CRC32().apply { update(expected) }.value.toInt()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val dest = tmp.newFolder()
        val file = tmp.newFile("wide-distance.zip")
        // Two method-9 matches: extend the stored prefix to 64 KiB, then
        // read from distance 65536 with a 65538-byte overlapping match.
        // This fixture was independently byte-checked with Info-ZIP 6.00.
        archive(file, listOf(Member(9, 0, packed, expected.size)), crc)
        val result = engine.run(file, dest, deleteEmptyZip = false)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertArrayEquals(expected, File(dest, "part-0").readBytes())
        assertEquals(22L, file.length())
    }

    @Test fun verifiesAesDeflate64AuthenticationAndExactCiphertextExtentBeforeCut() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        // AE-2 ciphertext and tag generated independently with Python PBKDF2/HMAC
        // and cryptography AES-CTR's little-endian counter keystream.
        val good = hex("000102030405060708090a0b0c0d0e0fc9017aa14c2dc11178602d81fdca82a619293f7a3a78")
        val authenticatedSuffix = hex("000102030405060708090a0b0c0d0e0fc9017aa14c2dc11178602d815d66d5d280d11294e9e299")
        val invalidTag = good.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
        val aesExtra = hex("0199070002004145030900")
        val file = tmp.newFile("method9-aes.zip")
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val password = "molt-codec".toCharArray()
        for ((ciphertext, key) in listOf(good to "wrong".toCharArray(), invalidTag to password, authenticatedSuffix to password)) {
            archive(file, listOf(Member(99, 1, ciphertext, extra = aesExtra)), crc = 0)
            val before = file.readBytes()
            assertTrue(engine.inspect(file, dest).requiresPassword)
            assertTrue(engine.run(file, dest, password = key.copyOf()) is LowSpaceRunResult.Failed)
            assertArrayEquals(before, file.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
            assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
        }
        archive(file, listOf(Member(99, 1, good, extra = aesExtra)), crc = 0)
        val result = engine.run(file, dest, deleteEmptyZip = false, password = password)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertArrayEquals(content, File(dest, "part-0").readBytes())
        assertEquals(22L, file.length())
    }
}
