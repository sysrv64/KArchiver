package com.kerneldroid.karchiver.data.isolation

import com.kerneldroid.karchiver.data.PreviewEntry
import com.kerneldroid.karchiver.data.PreviewListing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException

class ZipInspectionPolicyTest {
    private fun listing() = PreviewListing(
        listOf(PreviewEntry("a/", 0, true, false, 0, 493),
            PreviewEntry("a/әлем.txt", 12, false, true, 12345, 420)),
        encrypted = true
    )

    // Independent frame fixture, matching the native v2 byte contract.
    private fun encoded(): ByteArray = ByteArrayOutputStream().also {
        DataOutputStream(it).use { data ->
            data.writeInt(0x4b414932)
            data.writeByte(2)
            data.writeByte(1)
            data.writeInt(2)
            for (entry in listing().entries) {
                val name = entry.name.toByteArray(Charsets.UTF_8)
                data.writeInt(name.size)
                data.write(name)
                data.writeLong(entry.size)
                data.writeLong(entry.modified)
                data.writeInt(entry.mode)
                data.writeByte((if (entry.isDir) 1 else 0) or (if (entry.encrypted) 2 else 0))
            }
        }
    }.toByteArray()

    @Test
    fun wirePreservesAllTypedFields() {
        var checked = 0
        assertEquals(listing(), ArchiveInspectionWire.read(encoded()) { checked++ })
        assertEquals(2, checked)
    }

    @Test
    fun wireRejectsTruncatedOrTrailingFrame() {
        val bytes = encoded()
        assertThrows(IOException::class.java) {
            ArchiveInspectionWire.read(bytes.copyOf(bytes.size - 1))
        }
        assertThrows(IOException::class.java) {
            ArchiveInspectionWire.read(bytes + byteArrayOf(0))
        }
    }

    @Test
    fun wireRejectsUnboundedCountAndNameLength() {
        val badCount = encoded().also {
            java.nio.ByteBuffer.wrap(it).putInt(6, Int.MAX_VALUE)
        }
        val badName = encoded().also {
            java.nio.ByteBuffer.wrap(it).putInt(10, Int.MAX_VALUE)
        }
        assertThrows(IOException::class.java) { ArchiveInspectionWire.read(badCount) }
        assertThrows(IOException::class.java) { ArchiveInspectionWire.read(badName) }
    }

    @Test
    fun wireRejectsInvalidVersionUtf8FlagsAndEncryptedSummary() {
        assertThrows(IOException::class.java) {
            ArchiveInspectionWire.read(encoded().also { it[4] = 1 })
        }
        assertThrows(IOException::class.java) {
            ArchiveInspectionWire.read(encoded().also { it[14] = 0xc0.toByte() })
        }
        assertThrows(IOException::class.java) {
            ArchiveInspectionWire.read(encoded().also { it[it.lastIndex] = 4 })
        }
        assertThrows(IOException::class.java) {
            ArchiveInspectionWire.read(encoded().also { it[5] = 0 })
        }
    }

    @Test
    fun wireRejectsSignedOverflowFieldsAndOversizeFrame() {
        assertThrows(IOException::class.java) {
            ArchiveInspectionWire.read(encoded().also {
                java.nio.ByteBuffer.wrap(it).putLong(16, -1L)
            })
        }
        assertThrows(IOException::class.java) {
            ArchiveInspectionWire.read(encoded().also {
                java.nio.ByteBuffer.wrap(it).putLong(24, -1L)
            })
        }
        assertThrows(IOException::class.java) {
            ArchiveInspectionWire.read(ByteArray(ArchiveInspectionPolicy.MAX_RESULT_BYTES + 1))
        }
    }

    @Test
    fun inspectionRequestBoundsAndTypedPasswordStatus() {
        assertTrue(ArchiveInspectionPolicy.acceptsNameHint("test.tar.gz"))
        assertTrue(ArchiveInspectionPolicy.acceptsNameHint("әлем.txt.gz"))
        listOf("", ".", "..", "/tmp/file.zip", "a\\b", "nul\u0000.zip",
            "я".repeat(2049)).forEach {
            assertFalse(ArchiveInspectionPolicy.acceptsNameHint(it))
        }
        assertTrue(ArchiveInspectionPolicy.acceptsPasswordLength(null))
        assertTrue(ArchiveInspectionPolicy.acceptsPasswordLength(CharArray(4096) { 'a' }))
        assertTrue(ArchiveInspectionPolicy.acceptsPasswordLength("😀".repeat(1024).toCharArray()))
        assertFalse(ArchiveInspectionPolicy.acceptsPasswordLength("😀".repeat(1025).toCharArray()))
        assertFalse(ArchiveInspectionPolicy.acceptsPasswordLength("я".repeat(2049).toCharArray()))
        assertEquals("password required", IsolatedInspectionException(ArchiveInspectionStatus.fromCode(-2)!!).message)
        assertEquals("wrong password", IsolatedInspectionException(ArchiveInspectionStatus.fromCode(-3)!!).message)
        assertNull(ArchiveInspectionStatus.fromCode(0))
        assertNull(ArchiveInspectionStatus.fromCode(Int.MIN_VALUE))
        assertNull(ArchiveInspectionStatus.fromCode(ArchiveInspectionStatus.BUSY.code))
    }

    @Test
    fun queueBoundsWaitingRequestsAndReturnsPermitOnCancellation() = runBlocking {
        val queue = ArchiveInspectionQueue()
        val activeGate = CompletableDeferred<Unit>()
        val active = async(start = CoroutineStart.UNDISPATCHED) {
            queue.withRequest { activeGate.await(); 1 }
        }
        var secondRan = false
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            queue.withRequest { secondRan = true }
        }
        assertFalse(secondRan)
        val busy = runCatching { queue.withRequest { error("unexpected third admission") } }.exceptionOrNull()
        assertEquals(ArchiveInspectionStatus.BUSY, (busy as? IsolatedInspectionException)?.status)
        waiting.cancelAndJoin()
        val replacement = async(start = CoroutineStart.UNDISPATCHED) {
            queue.withRequest { 2 }
        }
        activeGate.complete(Unit)
        assertEquals(1, active.await())
        assertEquals(2, replacement.await())
        assertFalse(secondRan)
        assertEquals(3, queue.withRequest { 3 })
    }
}
