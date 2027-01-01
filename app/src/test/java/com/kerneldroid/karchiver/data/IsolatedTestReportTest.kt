package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.data.isolation.ArchiveInspectionStatus
import com.kerneldroid.karchiver.data.isolation.IsolatedInspectionException
import org.junit.Assert.*
import org.junit.Test

class IsolatedTestReportTest {
    private val success = """{"ok":true,"entries":2,"totalSize":48,"failures":[],"passwordRequired":false}"""

    @Test fun successfulReportPreservesCounts() {
        val report = parseIsolatedTestReport(success)
        assertEquals(TestReport(2, 48L, emptyList(), false), report)
        assertTrue(report.ok)
    }

    @Test fun verifyAcceptsStreamingTotalsThroughTheTransactionLimit() {
        val limit = 64L * 1024 * 1024 * 1024
        assertEquals(limit, parseIsolatedTestReport(success.replace("48", limit.toString())).totalSize)
        assertThrows(IsolatedInspectionException::class.java) {
            parseIsolatedTestReport(success.replace("48", (limit + 1).toString()))
        }
    }

    @Test fun ordinaryFailureReportPreservesDiagnostics() {
        val report = parseIsolatedTestReport(
            """{"entries":1,"ok":false,"totalSize":48,"passwordRequired":false,"failures":[{"name":"notes β.txt","reason":"checksum mismatch"}]}"""
        )
        assertFalse(report.ok)
        assertEquals(listOf(TestFailure("notes β.txt", "checksum mismatch")), report.failures)
    }

    @Test fun incompleteOrInconsistentReportCannotBeDisplayedAsSuccess() {
        for (report in listOf(
            """{}""",
            """{"ok":true,"entries":1,"totalSize":5,"failures":[]}""",
            success.replace("\"ok\":true", "\"ok\":false"),
            success.replace("\"entries\":2", "\"entries\":-1"),
            success.dropLast(1),
            success + " extra",
            success.replace("\"entries\":2", "\"entries\":2,\"entries\":2"),
        )) {
            assertEquals(ArchiveInspectionStatus.INVALID,
                assertThrows(IsolatedInspectionException::class.java) { parseIsolatedTestReport(report) }.status)
        }
    }

    @Test fun completePasswordRequiredReportIsNotSuccess() {
        val report = success.replace("\"ok\":true", "\"ok\":false").replace(
            "\"passwordRequired\":false", "\"passwordRequired\":true"
        )
        assertEquals(ArchiveInspectionStatus.PASSWORD_REQUIRED,
            assertThrows(IsolatedInspectionException::class.java) { parseIsolatedTestReport(report) }.status)
    }
}
