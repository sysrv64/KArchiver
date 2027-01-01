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
    fun transactionOutputAndResponseHaveIndependentLimits() {
        val limit = 17L * 1024 * 1024 * 1024
        val extraction = ArchiveInspectionOperation.fromRequest(4, """{"op":"extract"}""", limit)
        val edit = ArchiveInspectionOperation.fromRequest(5, """{"op":"add"}""", limit)
        for (request in listOf(extraction, edit)) {
            assertTrue(request.transaction)
            assertEquals(limit, request.nativeResultLimit)
            assertEquals(ArchiveInspectionPolicy.TRANSACTION_TIMEOUT_MS, request.timeoutMs)
            assertFalse(request.acceptsResponse(0, false))
            assertFalse(request.acceptsResponse(request.mappingCapacity + 1, true))
            for (bad in listOf(-1L, 0L, (1L shl 40) + 1)) {
                assertThrows(IsolatedInspectionException::class.java) {
                    ArchiveInspectionOperation.fromRequest(request.kind.code, request.argument, bad)
                }
            }
        }
        assertEquals(capacity, extraction.mappingCapacity.toLong())
        assertEquals(256, edit.mappingCapacity)
        assertFalse(edit.acceptsResponse(7, true))
        assertTrue(edit.acceptsResponse(8, true))
        val verifier = ArchiveInspectionOperation.fromRequest(2, "", capacity)
        assertFalse(verifier.transaction)
        assertTrue(verifier.longRunning)
        assertEquals(ArchiveInspectionOperation.MAX_VERIFY_REPORT_BYTES.toLong(), verifier.nativeResultLimit)
        assertThrows(IsolatedInspectionException::class.java) {
            ArchiveInspectionOperation.fromRequest(2, "ignored", capacity)
        }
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

    @Test
    fun mappingCapacityFollowsOperationAndKeepsLegacyRequestEnvelope() {
        val catalog = ArchiveInspectionOperation.fromRequest(0, "", capacity)
        val verify = ArchiveInspectionOperation.fromRequest(2, "", capacity)
        val member = ArchiveInspectionOperation.read("small.txt", 128)
        val empty = ArchiveInspectionOperation.read("empty.txt", 0)
        assertEquals(capacity, catalog.mappingCapacity.toLong())
        assertEquals(capacity, verify.maxBytes)
        assertEquals(ArchiveInspectionOperation.MAX_VERIFY_REPORT_BYTES, verify.mappingCapacity)
        assertEquals(verify.mappingCapacity.toLong(), verify.nativeResultLimit)
        assertEquals(128, member.mappingCapacity)
        assertEquals(128L, member.nativeResultLimit)
        assertEquals(1, empty.mappingCapacity)
        assertEquals(0L, empty.nativeResultLimit)
        assertTrue(empty.acceptsResponse(0, false))
        assertFalse(empty.acceptsResponse(1, true))
    }

    @Test
    fun siftUsesSeparateBoundedArgumentAndRejectsCredentials() {
        val request = """{"needles":["әлем"],"includeIndex":true}"""
        val sift = ArchiveInspectionOperation.fromRequest(
            3, request, ArchiveInspectionOperation.MAX_SIFT_REPORT_BYTES.toLong()
        )
        assertEquals(ArchiveInspectionOperation.Kind.SIFT, sift.kind)
        assertEquals(request, sift.argument)
        assertEquals(request, sift.siftRequest)
        assertEquals("", sift.entryName)
        assertEquals(ArchiveInspectionOperation.MAX_SIFT_REPORT_BYTES, sift.mappingCapacity)
        assertTrue(sift.acceptsPasswordBytes(0))
        assertFalse(sift.acceptsPasswordBytes(1))
        assertFalse(sift.acceptsPasswordBytes(-1))
        assertTrue(ArchiveInspectionOperation.verify().acceptsPasswordBytes(8))
        assertFalse(sift.acceptsResponse(0, false))
        assertTrue(sift.acceptsResponse(1, true))
        assertFalse(sift.acceptsResponse(1, false))
        assertTrue(sift.acceptsResponse(sift.mappingCapacity, true))
        assertFalse(sift.acceptsResponse(sift.mappingCapacity + 1, true))
        assertTrue(sift.acceptsResponse(ArchiveInspectionStatus.LIMIT.code, false))
        assertFalse(sift.acceptsResponse(ArchiveInspectionStatus.LIMIT.code, true))
        assertFalse(sift.acceptsResponse(ArchiveInspectionStatus.TIMEOUT.code, false))
        assertThrows(IsolatedInspectionException::class.java) {
            ArchiveInspectionOperation.fromRequest(3, request, 1024)
        }
        assertThrows(IsolatedInspectionException::class.java) {
            ArchiveInspectionOperation.fromRequest(99, request, capacity)
        }
    }

    @Test
    fun siftRequestIsBoundedBeforeBindingIncludingMultibyteUtf8() {
        val cap = ArchiveInspectionOperation.MAX_SIFT_REQUEST_BYTES
        assertEquals(ArchiveInspectionStatus.LIMIT,
            assertThrows(IsolatedInspectionException::class.java) {
                ArchiveInspectionOperation.sift("a".repeat(cap + 1))
            }.status)
        assertEquals(ArchiveInspectionStatus.LIMIT,
            assertThrows(IsolatedInspectionException::class.java) {
                ArchiveInspectionOperation.sift("я".repeat(cap / 2 + 1))
            }.status)
        for (bad in listOf("", "\u0000", "\uD800")) {
            assertEquals(ArchiveInspectionStatus.INVALID,
                assertThrows(IsolatedInspectionException::class.java) {
                    ArchiveInspectionOperation.sift(bad)
                }.status)
        }
        val request = """{"candidates":["${"я".repeat((cap - 32) / 2)}"]}"""
        assertEquals(request, ArchiveInspectionOperation.sift(request).siftRequest)
    }

    @Test
    fun siftResponseDecodesOnlyStrictUtf8AndPositiveLength() {
        val report = """{"format":"ZIP","entries":[],"matches":[],"truncated":false}"""
        assertEquals(report, ArchiveInspectionOperation.decodeSift(report.toByteArray()))
        for (bad in listOf(ByteArray(0), byteArrayOf(0xc3.toByte()))) {
            assertEquals(ArchiveInspectionStatus.INVALID,
                assertThrows(IsolatedInspectionException::class.java) {
                    ArchiveInspectionOperation.decodeSift(bad)
                }.status)
        }
    }
}
