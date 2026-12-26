package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

class MoltZipMetadataTest {
    @get:Rule val tmp = TemporaryFolder()

    private data class Member(
        val name: ByteArray,
        val payload: ByteArray = "payload".toByteArray(),
        val flags: Int = 0,
        val centralExtra: ByteArray = byteArrayOf(),
        val localExtra: ByteArray = byteArrayOf(),
        val descriptor: ByteArray = byteArrayOf(),
        val neededVersion: Int = 20,
        val madeBy: Int = 0,
        val attributes: Int = 0,
        val localCrcOverride: Int? = null,
    )

    private fun little(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    private fun crc(bytes: ByteArray) = CRC32().apply { update(bytes) }.value.toInt()
    private fun archive(members: List<Member>): ByteArray {
        val data = ByteArrayOutputStream()
        val central = ByteArrayOutputStream()
        for (member in members) {
            val offset = data.size()
            val flags = member.flags or if (member.descriptor.isEmpty()) 0 else 8
            val checksum = crc(member.payload)
            val usesDescriptor = flags and 8 != 0
            val storedSize = if (usesDescriptor) 0 else member.payload.size
            data.write(little(30).putInt(0x04034b50).putShort(member.neededVersion.toShort())
                .putShort(flags.toShort()).putShort(0).putInt(0)
                .putInt(member.localCrcOverride ?: if (usesDescriptor) 0 else checksum)
                .putInt(storedSize).putInt(storedSize).putShort(member.name.size.toShort())
                .putShort(member.localExtra.size.toShort()).array())
            data.write(member.name)
            data.write(member.localExtra)
            data.write(member.payload)
            data.write(member.descriptor)
            central.write(little(46).putInt(0x02014b50).putShort((member.madeBy * 256 + 20).toShort())
                .putShort(member.neededVersion.toShort()).putShort(flags.toShort()).putShort(0)
                .putInt(0).putInt(checksum).putInt(member.payload.size).putInt(member.payload.size)
                .putShort(member.name.size.toShort()).putShort(member.centralExtra.size.toShort())
                .putShort(0).putShort(0).putShort(0).putInt(member.attributes).putInt(offset).array())
            central.write(member.name)
            central.write(member.centralExtra)
        }
        return data.toByteArray() + central.toByteArray() +
            little(22).putInt(0x06054b50).putShort(0).putShort(0)
                .putShort(members.size.toShort()).putShort(members.size.toShort())
                .putInt(central.size()).putInt(data.size()).putShort(0).array()
    }

    private fun unicode(name: ByteArray, path: ByteArray, crcValue: Int = crc(name)): ByteArray =
        little(9 + path.size).putShort(0x7075).putShort((5 + path.size).toShort())
            .put(1.toByte()).putInt(crcValue).put(path).array()

    private fun descriptor(payload: ByteArray, signed: Boolean, wide: Boolean): ByteArray =
        little((if (signed) 4 else 0) + if (wide) 20 else 12).apply {
            if (signed) putInt(0x08074b50)
            putInt(crc(payload))
            if (wide) putLong(payload.size.toLong()).putLong(payload.size.toLong())
            else putInt(payload.size).putInt(payload.size)
        }.array()

    @Test fun descriptorsWithSignatureValuedCrcAndLateZip64SizesSurvivePhysicalCuts() {
        // Exact CRC of a four-byte synthetic payload is the optional descriptor
        // signature. Stock Info-ZIP 6.00 and 7-Zip 26.06 verified each of the
        // four legal signed/unsigned, 32/64-bit descriptor combinations.
        val sigCrc = byteArrayOf(0xac.toByte(), 0x0a, 0x7a, 0xd5.toByte())
        assertEquals(0x08074b50, crc(sigCrc))
        val variants = listOf(false, true).flatMap { signed ->
            listOf(false, true).map { wide ->
                Member("descriptor-$signed-$wide".toByteArray(), payload = sigCrc,
                    descriptor = descriptor(sigCrc, signed, wide), neededVersion = if (wide) 45 else 20)
            }
        }
        // Zero-size descriptors can make both widths appear to match. The
        // following record must prove their real physical boundary.
        val zero = variants + listOf(false, true).map { wide ->
            Member("zero-$wide".toByteArray(), payload = byteArrayOf(),
                descriptor = descriptor(byteArrayOf(), true, wide), neededVersion = if (wide) 45 else 20)
        }
        val all = zero + List(MoltBatchWindow.MAX_FILES) { i -> Member("tail-$i".toByteArray()) }
        val src = tmp.newFile("descriptors.zip").apply { writeBytes(archive(all)) }
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val plan = engine.inspect(src, dest)
        assertTrue(plan.toString(), plan.eligible)
        var pause = false
        val first = engine.run(src, dest, deleteEmptyZip = false, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) pause = true
        }, isCancelled = { pause })
        assertTrue(first.toString(), first is LowSpaceRunResult.Paused)
        assertEquals(zero.size, engine.inspect(src, dest).fileCount)
        for (member in zero) assertFalse(File(dest, String(member.name)).exists())
        val result = engine.resumePendingJob(expectedArchive = src, expectedDestination = dest)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        for (member in all) assertArrayEquals(member.payload, File(dest, String(member.name)).readBytes())
        assertEquals(22L, src.length())
    }

    @Test fun lateZip64StreamingDescriptorsMeasureOffsetsBeyondFourGiBWithoutHugeBuffers() {
        // Virtual sparse all-zero payload, CRC-32 independently calculated
        // with zlib crc32_combine64. Parser validation must not read or
        // allocate the payload, only its physical metadata and boundaries.
        val size = 0x1_0000_0011L
        val crc = 0x671BCF4D
        val name = "large-zero.bin".toByteArray()
        val local = little(30).putInt(0x04034b50).putShort(45).putShort(8)
            .putShort(0).putInt(0).putInt(0).putInt(0).putInt(0)
            .putShort(name.size.toShort()).putShort(0).array() + name
        val extra = little(20).putShort(1).putShort(16).putLong(size).putLong(size).array()
        val central = little(46).putInt(0x02014b50).putShort(45).putShort(45)
            .putShort(8).putShort(0).putInt(0).putInt(crc).putInt(-1).putInt(-1)
            .putShort(name.size.toShort()).putShort(extra.size.toShort())
            .putShort(0).putShort(0).putShort(0).putInt(0).putInt(0).array() + name + extra
        for (signed in listOf(false, true)) {
            val desc = little(if (signed) 24 else 20).apply {
                if (signed) putInt(0x08074b50)
                putInt(crc).putLong(size).putLong(size)
            }.array()
            val payloadEnd = local.size + size
            val cdOffset = payloadEnd + desc.size
            val zip64End = little(56).putInt(0x06064b50).putLong(44).putShort(45).putShort(45)
                .putInt(0).putInt(0).putLong(1).putLong(1)
                .putLong(central.size.toLong()).putLong(cdOffset).array()
            val locator = little(20).putInt(0x07064b50)
                .putInt(0).putLong(cdOffset + central.size).putInt(1).array()
            val end = little(22).putInt(0x06054b50).putShort(0).putShort(0)
                .putShort(1).putShort(1).putInt(central.size).putInt(-1).putShort(0).array()
            val tail = desc + central + zip64End + locator + end
            var totalRead = 0L
            val virtual = object : RandomAccessSource {
                override val length = payloadEnd + tail.size
                override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                    totalRead += count
                    repeat(count) { i ->
                        val physical = offset + i
                        buffer[dstOffset + i] = when {
                            physical < local.size -> local[physical.toInt()]
                            physical >= payloadEnd -> tail[(physical - payloadEnd).toInt()]
                            else -> 0
                        }
                    }
                }
                override fun close() = Unit
            }
            val parsed = LowSpaceZipFormat.parse(virtual)
            assertTrue(parsed.usesZip64)
            val entry = parsed.physicalEntries.single()
            assertEquals(size, entry.uncompressedSize)
            assertEquals(size, entry.packedSize)
            assertEquals(local.size.toLong(), entry.dataOffset)
            assertEquals(cdOffset, entry.endOffset)
            assertEquals(cdOffset, parsed.cdOffset)
            assertTrue("Only bounded metadata reads, got $totalRead", totalRead < 128 * 1024L)
        }
    }

    @Test fun zipUsesStandardCp437AndConsistentUnicodePathWhileIgnoringStaleCrc() {
        val legacy = byteArrayOf('c'.code.toByte(), 'a'.code.toByte(), 'f'.code.toByte(), 0x82.toByte()) +
            ".txt".toByteArray()
        val raw = "long-legacy".toByteArray()
        val both = unicode(raw, "海-имя.txt".toByteArray())
        val only = "central".toByteArray()
        val central = unicode(only, "центральный.txt".toByteArray())
        val stale = "stale".toByteArray()
        // A stale Unicode field does not describe the current raw name and
        // must be ignored, even when the stale path is itself invalid UTF-8.
        val staleField = unicode(stale, byteArrayOf(0xff.toByte()), crc(stale) xor 1)
        val all = listOf(
            Member(legacy),
            Member(raw, centralExtra = both, localExtra = both),
            Member(only, centralExtra = central),
            Member(stale, centralExtra = staleField, localExtra = staleField)
        )
        val src = tmp.newFile("unicode.zip").apply { writeBytes(archive(all)) }
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        assertTrue(engine.inspect(src, dest).eligible)
        val result = engine.run(src, dest, deleteEmptyZip = false)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertEquals(setOf("café.txt", "海-имя.txt", "центральный.txt", "stale"), dest.list()!!.toSet())
        for (file in dest.listFiles()!!) assertArrayEquals("payload".toByteArray(), file.readBytes())
    }

    @Test fun ambiguousMetadataAndInvalidDescriptorLeaveArchiveIntact() {
        val raw = "legacy".toByteArray()
        val a = unicode(raw, "valid.txt".toByteArray())
        val b = unicode(raw, "other.txt".toByteArray())
        val stale = unicode(raw, "valid.txt".toByteArray(), crc(raw) xor 1)
        val invalidUtf8 = unicode(raw, byteArrayOf(0xff.toByte()))
        val payload = "descriptor".toByteArray()
        val correct = descriptor(payload, false, false)
        val members = listOf(
            Member(raw, centralExtra = a, localExtra = b),
            Member(raw, localExtra = a),
            Member(raw, centralExtra = a + b),
            Member(raw, centralExtra = a, localExtra = a + a),
            Member(raw, centralExtra = invalidUtf8),
            Member(raw, localExtra = invalidUtf8, centralExtra = a),
            Member(raw, centralExtra = a, localExtra = stale + b),
            Member(raw, centralExtra = a, flags = 1 shl 11),
            Member(byteArrayOf(0xff.toByte()), flags = 1 shl 11),
            Member(raw, centralExtra = byteArrayOf(1, 2, 3, 0)), // overlong unknown field
            Member(raw, localExtra = byteArrayOf(1, 2, 3, 0)),
            Member(raw, payload = payload, descriptor = correct.copyOf().apply { this[4]++ }),
            Member(raw, payload = payload, descriptor = correct.copyOf().apply { this[8]++ }),
            Member(raw, payload = payload, descriptor = correct, localCrcOverride = 7),
            Member(raw, madeBy = 19, attributes = (0xA1FF shl 16)), // Darwin Unix symlink
            Member(raw, madeBy = 19, attributes = (0x21FF shl 16)) // Darwin char device
        ) + listOf(4, 5, 6, 7, 8, 9, 10, 12, 13, 14, 15).map { bit ->
            Member(raw, flags = 1 shl bit)
        }
        for ((i, member) in members.withIndex()) {
            val original = archive(listOf(member))
            val src = tmp.newFile("bad-zip-$i.zip").apply { writeBytes(original) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            val plan = engine.inspect(src, dest)
            assertFalse("variant $i: $plan", plan.eligible)
            assertTrue(engine.run(src, dest) is LowSpaceRunResult.Failed)
            assertArrayEquals(original, src.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
            assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
        }
    }

    @Test fun actualWinZipAesArchiveRequiresMatchingLocalAndCentralMetadata() {
        // Official 7-Zip 26.06 test archive using method 99, AE-2 and AES-256
        // over STORE. This is not a library-internal encoder round trip.
        val original = requireNotNull(javaClass.getResourceAsStream("/molt/aes-metadata.zip")).use { it.readBytes() }
        val central = little(4).putInt(0x02014b50).array()
        val cd = (0 until original.size - 4).last { at -> central.indices.all { original[at + it] == central[it] } }
        val marker = byteArrayOf(1, 0x99.toByte(), 7, 0, 2, 0, 'A'.code.toByte(), 'E'.code.toByte(), 3, 0, 0)
        val localAes = (0 until cd - marker.size).first { at -> marker.indices.all { original[at + it] == marker[it] } }
        val bad = listOf(
            original.clone().apply { this[localAes + 8] = 2 }, // AES strength
            original.clone().apply { this[localAes + 4] = 1 }, // AE version
            original.clone().apply { this[localAes + 9] = 8 }, // hidden actual compression method
            original.clone().apply { this[localAes] = 0 }, // missing local AES marker
            original.clone().apply { this[localAes + 6] = 'X'.code.toByte() }, // wrong vendor
            original.clone().apply { this[14] = 7; this[cd + 16] = 7 }, // AE-2 nonzero CRC
        )
        val src = tmp.newFile("aes.zip")
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        for (bytes in bad) {
            src.writeBytes(bytes)
            val plan = engine.inspect(src, dest)
            assertFalse(plan.toString(), plan.eligible)
            assertTrue(engine.run(src, dest, password = "Molt-metadata-test".toCharArray()) is LowSpaceRunResult.Failed)
            assertArrayEquals(bytes, src.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
        }
        src.writeBytes(original)
        val plan = engine.inspect(src, dest)
        assertTrue(plan.toString(), plan.eligible && plan.requiresPassword)
        val result = engine.run(src, dest, password = "Molt-metadata-test".toCharArray(), deleteEmptyZip = false)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertEquals("Molt AES metadata fixture\n", File(dest, "payload.txt").readText())
    }
}
