package com.kerneldroid.karchiver.data.isolation

import com.kerneldroid.karchiver.data.PreviewEntry
import com.kerneldroid.karchiver.data.PreviewListing
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipInspectionPolicyTest {
    private fun fixture(): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use {
            it.putNextEntry(ZipEntry("folder/"))
            it.closeEntry()
            it.putNextEntry(ZipEntry("folder/мир.txt"))
            it.write("fixture".toByteArray())
            it.closeEntry()
            it.setComment("comment")
        }
    }.toByteArray()

    @Test
    fun conventionalSingleDiskSelected() {
        val bytes = fixture()
        assertTrue(ClassicZipInspectionPolicy.admitted(bytes, bytes.size.toLong()))
    }

    @Test
    fun otherDiskAndZip64NotSelected() {
        val bytes = fixture()
        val eocd = bytes.size - 22 - "comment".length
        bytes[eocd + 4] = 1
        assertFalse(ClassicZipInspectionPolicy.admitted(bytes, bytes.size.toLong()))
        bytes[eocd + 4] = 0
        bytes[eocd + 10] = -1
        bytes[eocd + 11] = -1
        assertFalse(ClassicZipInspectionPolicy.admitted(bytes, bytes.size.toLong()))
    }

    @Test
    fun incompleteOrInconsistentEndRecordNotSelected() {
        val bytes = fixture()
        assertFalse(ClassicZipInspectionPolicy.admitted(bytes.copyOf(bytes.size - 1), bytes.size.toLong() - 1))
        assertFalse(ClassicZipInspectionPolicy.admitted(bytes, bytes.size.toLong() + 1))
        assertFalse(ClassicZipInspectionPolicy.admitted(ByteArray(22), 22))
    }

    @Test
    fun classicSplitSiblingsPreserveExistingDispatcher() {
        assertTrue(ClassicZipInspectionPolicy.isClassicSibling("sample.ZIP", "SAMPLE.Z01"))
        assertTrue(ClassicZipInspectionPolicy.isClassicSibling("sample.zip", "sample.z123"))
        assertFalse(ClassicZipInspectionPolicy.isClassicSibling("sample.zip", "sample.z1.txt"))
        assertFalse(ClassicZipInspectionPolicy.isClassicSibling("sample.zip", "sample.zip"))
        assertFalse(ClassicZipInspectionPolicy.isClassicSibling("sample.zip", "other.z01"))
    }

    private fun listing() = PreviewListing(
        listOf(PreviewEntry("a/", 0, true, false, 0, 493),
            PreviewEntry("a/әлем.txt", 12, false, true, 12345, 420)),
        encrypted = true
    )

    private fun encoded(): ByteArray = ByteArrayOutputStream().also {
        ZipInspectionWire.write(it, 99000, listing())
    }.toByteArray()

    @Test
    fun wirePreservesAllTypedFields() {
        val response = ZipInspectionWire.read(ByteArrayInputStream(encoded()))
        assertEquals(99000, response.workerUid)
        assertEquals(listing(), response.listing)
    }

    @Test
    fun wireRejectsTruncatedOrTrailingFrame() {
        val bytes = encoded()
        assertThrows(IOException::class.java) {
            ZipInspectionWire.read(ByteArrayInputStream(bytes.copyOf(bytes.size - 1)))
        }
        assertThrows(IOException::class.java) {
            ZipInspectionWire.read(ByteArrayInputStream(bytes + byteArrayOf(0)))
        }
    }

    @Test
    fun wireRejectsUnboundedCountAndNameLength() {
        fun header(count: Int, nameSize: Int? = null): ByteArray = ByteArrayOutputStream().also {
            DataOutputStream(it).use { data ->
                data.writeInt(0x4b5a4931)
                data.writeByte(1)
                data.writeInt(99000)
                data.writeByte(0)
                data.writeInt(count)
                if (nameSize != null) data.writeInt(nameSize)
            }
        }.toByteArray()
        assertThrows(IOException::class.java) {
            ZipInspectionWire.read(ByteArrayInputStream(header(Int.MAX_VALUE)))
        }
        assertThrows(IOException::class.java) {
            ZipInspectionWire.read(ByteArrayInputStream(header(1, Int.MAX_VALUE)))
        }
    }
}
