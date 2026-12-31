package com.kerneldroid.karchiver.data.isolation

import org.junit.Assert.*
import org.junit.Test

class ArchiveInspectionOperationTest {
    private val capacity = ArchiveInspectionPolicy.MAX_RESULT_BYTES.toLong()

    @Test
    fun catalogAndVerificationRetainStrictPositiveResponseLengths() {
        val catalog = ArchiveInspectionOperation.fromRequest(0, "", capacity)
        assertTrue(catalog.acceptsResponse(ArchiveInspectionWire.HEADER_BYTES, true))
        assertFalse(catalog.acceptsResponse(0, false))
        val verification = ArchiveInspectionOperation.fromRequest(2, "", capacity)
        assertTrue(verification.acceptsResponse(1, true))
        assertFalse(verification.acceptsResponse(0, false))
        assertTrue(verification.acceptsResponse(ArchiveInspectionOperation.MAX_VERIFY_REPORT_BYTES, true))
        assertFalse(verification.acceptsResponse(ArchiveInspectionOperation.MAX_VERIFY_REPORT_BYTES + 1, true))
    }

    @Test
    fun selectedMemberUsesExactIdentifierAndCallerBound() {
        val selected = ArchiveInspectionOperation.fromRequest(1, "books/әлем.txt", 48)
        assertEquals("books/әлем.txt", selected.entryName)
        assertEquals(48L, selected.maxBytes)
        assertTrue(selected.acceptsResponse(0, false))
        assertFalse(selected.acceptsResponse(0, true))
        assertTrue(selected.acceptsResponse(48, true))
        assertFalse(selected.acceptsResponse(49, true))
        assertFalse(selected.acceptsResponse(48, false))
        val empty = ArchiveInspectionOperation.read("empty.txt", 0)
        assertTrue(empty.acceptsResponse(0, false))
        assertFalse(empty.acceptsResponse(1, true))
    }

    @Test
    fun typedFailuresNeverCarryMemory() {
        val request = ArchiveInspectionOperation.read("readme.txt", 4096)
        for (status in listOf(ArchiveInspectionStatus.PASSWORD_REQUIRED,
            ArchiveInspectionStatus.WRONG_PASSWORD, ArchiveInspectionStatus.UNSUPPORTED)) {
            assertTrue(request.acceptsResponse(status.code, false))
            assertFalse(request.acceptsResponse(status.code, true))
        }
        assertFalse(request.acceptsResponse(ArchiveInspectionStatus.TIMEOUT.code, false))
    }

    @Test
    fun operationParametersAreCheckedBeforeOpeningWorker() {
        for (name in listOf("", "a\u0000b", "\uD800", "я".repeat(100_000))) {
            assertEquals(ArchiveInspectionStatus.INVALID,
                assertThrows(IsolatedInspectionException::class.java) {
                    ArchiveInspectionOperation.read(name, capacity)
                }.status)
        }
        assertEquals(ArchiveInspectionStatus.LIMIT,
            assertThrows(IsolatedInspectionException::class.java) {
                ArchiveInspectionOperation.read("file.txt", capacity + 1)
            }.status)
        assertThrows(IsolatedInspectionException::class.java) {
            ArchiveInspectionOperation.fromRequest(0, "ignored", capacity)
        }
        assertThrows(IsolatedInspectionException::class.java) {
            ArchiveInspectionOperation.fromRequest(2, "", 1)
        }
    }

    @Test
    fun verificationReportUsesStrictUtf8() {
        val report = """{"ok":true,"entries":1,"totalSize":5,"failures":[],"passwordRequired":false}"""
        assertEquals(report, ArchiveInspectionOperation.decodeVerification(report.toByteArray()))
        assertThrows(IsolatedInspectionException::class.java) {
            ArchiveInspectionOperation.decodeVerification(ByteArray(0))
        }
        assertThrows(IsolatedInspectionException::class.java) {
            ArchiveInspectionOperation.decodeVerification(byteArrayOf(0xc3.toByte()))
        }
    }
}
