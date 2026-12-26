package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32

class MoltRarPasswordWorkTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun includesPlaintextDependentsAndDirectoryVerifiersInTheCost() {
        val work = MoltRarPasswordWork(true, 40, "test")
        work.member(false, false, 3)
        work.member(false, true, 0)
        work.member(true, false, 1)
        val rejected = assertThrows(LowSpaceException::class.java) { work.member(false, true, 0) }
        assertEquals(LowSpaceFailure.UNSUPPORTED_ENCRYPTION, rejected.failure)
    }

    @Test fun resetsSolidHistoryWithoutResettingAggregateWorkAndRejectsOverflow() {
        val work = MoltRarPasswordWork(true, 32, "test")
        work.member(false, false, 3)
        work.member(false, true, 2)
        work.member(false, false, 0)
        work.member(false, true, 0)
        val failed = assertThrows(LowSpaceException::class.java) { work.member(false, false, 1) }
        assertEquals(LowSpaceFailure.UNSUPPORTED_ENCRYPTION, failed.failure)
        for (solid in listOf(false, true)) {
            val overflow = assertThrows(LowSpaceException::class.java) {
                MoltRarPasswordWork(solid, Long.MAX_VALUE, "test").member(false, false, Long.MAX_VALUE)
            }
            assertEquals(LowSpaceFailure.UNSUPPORTED_ENCRYPTION, overflow.failure)
        }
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
    private fun word(value: Long) = ByteArray(4) { (value ushr (it * 8)).toByte() }
    private fun crc(bytes: ByteArray) = CRC32().apply { update(bytes) }.value
    private fun header(data: ByteArray): ByteArray = (vint(data.size) + data).let { word(crc(it)) + it }
    private fun rar5(): ByteArray = ByteArrayOutputStream().apply {
        write(byteArrayOf(82, 97, 114, 33, 26, 7, 1, 0))
        write(header(byteArrayOf(1, 0, 0)))
        // Structurally valid, nonzero check record. The aggregate parser
        // budget must reject before any actual key derivation.
        val check = ByteArray(8) { 1 }
        val encryption = byteArrayOf(1, 0, 1, 20) + ByteArray(32) + check +
            sha256Digest().digest(check).copyOf(4)
        val extra = vint(encryption.size) + encryption
        repeat(129) {
            val name = "dir-$it".toByteArray()
            val fields = byteArrayOf(2, 3) + vint(extra.size) + byteArrayOf(0, 5, 0, 16) +
                word(0) + byteArrayOf(0, 0) + vint(name.size) + name + extra
            write(header(fields))
        }
        write(byteArrayOf(25, -78, 58, 53, 3, 5, 0, 0))
    }.toByteArray()

    private fun rar4(): ByteArray = ByteArrayOutputStream().apply {
        write("526172211a0700cf907300000d00000000000000".chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        repeat(2049) {
            val name = "file-$it".toByteArray()
            val block = ByteArray(32 + name.size + 8)
            block[2] = 0x74
            block[3] = 4 // PASSWORD
            block[4] = 0x84.toByte() // LONG_BLOCK and SALT
            block[5] = block.size.toByte()
            block[6] = (block.size ushr 8).toByte()
            block[7] = 16 // Packed AES block.
            block[11] = 11 // Nonempty stored data.
            block[15] = 2 // Windows.
            block[24] = 29
            block[25] = 0x30
            block[26] = name.size.toByte()
            block[28] = 32
            name.copyInto(block, 32)
            val checksum = CRC32().apply { update(block, 2, block.size - 2) }.value
            block[0] = checksum.toByte()
            block[1] = (checksum ushr 8).toByte()
            write(block)
            write(ByteArray(16))
        }
        write(LowSpaceRarFormat.endHeader)
    }.toByteArray()

    @Test fun excessiveEncryptedMetadataIsRefusedBeforePublicationOrPasswordDerivation() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        for (bytes in listOf(rar5(), rar4())) {
            val archive = File(tmp.root, "over-budget.rar").apply { writeBytes(bytes) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            val plan = engine.inspect(archive, dest)
            assertEquals(plan.toString(), LowSpaceFailure.UNSUPPORTED_ENCRYPTION, plan.failure)
            val result = engine.run(archive, dest, false, password = "irrelevant".toCharArray())
            assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
            assertEquals(LowSpaceFailure.UNSUPPORTED_ENCRYPTION, (result as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(bytes, archive.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
            assertNull(engine.loadPendingJob())
        }
    }
}
