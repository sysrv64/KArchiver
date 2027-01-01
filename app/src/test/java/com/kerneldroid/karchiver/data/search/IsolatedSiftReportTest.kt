package com.kerneldroid.karchiver.data.search

import com.kerneldroid.karchiver.data.isolation.ArchiveInspectionStatus
import com.kerneldroid.karchiver.data.isolation.IsolatedInspectionException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class IsolatedSiftReportTest {
    private val normal = """{"format":"zip","entries":[{"name":"docs/notes β.txt","size":20,"mtimeMs":null,"isDirectory":false}],"matches":[{"term":0,"name":"docs/notes β.txt","line":3,"snippet":"hello"}],"skippedEncrypted":0,"skippedLimit":0,"skippedBinary":0,"skippedCorrupt":0,"truncated":false,"unsupported":false,"scannedBytes":20}"""

    private fun parse(report: String = normal, terms: Int = 1, index: Boolean = true,
                      limit: Long = 64, hide: Boolean = false) =
        parseIsolatedSiftReport(report, terms, index, limit, hide)

    @Test fun acceptsCompleteNativeSchema() {
        val report = parse()
        assertEquals(listOf(SiftMember("docs/notes β.txt", 20L, null)), report.index.entries)
        assertEquals(listOf(SiftHit(0, "docs/notes β.txt", 3, "hello")), report.hits)
        assertEquals(0, report.limited)
        assertFalse(report.truncated)
    }

    @Test fun partialSearchIsNotACompleteNegative() {
        val report = parse(normal.replace("\"truncated\":false", "\"truncated\":true"))
        assertEquals(1, report.limited)
        assertTrue(report.truncated)
    }

    @Test fun enforcesRequestShapeAndBudget() {
        for (action in listOf<() -> Any>(
            { parse(terms = 0) },
            { parse(index = false) },
            { parse(limit = 18) },
            { parse(normal.replace("docs/notes β.txt", ".hidden/notes.txt"), hide = true) }
        )) {
            assertEquals(ArchiveInspectionStatus.INVALID,
                assertThrows(IsolatedInspectionException::class.java) { fail("Unexpected successful result ${action()}") }.status)
        }
        assertEquals(1, parse(limit = 19).hits.size) // Native one-byte EOF lookahead.
    }

    @Test fun requiresCompleteNonAmbiguousFields() {
        val reports = listOf(
            normal.replace("\"scannedBytes\":20", "\"unknown\":20"),
            normal.replace("\"skippedLimit\":0", "\"skippedLimit\":0,\"skippedLimit\":0"),
            normal.replace("\"mtimeMs\":null,", ""),
            normal.replace("\"format\":\"zip\"", "\"format\":\"unknown\""),
            normal.replace("\"size\":20", "\"size\":-20"),
            normal.dropLast(1),
            normal + " extra"
        )
        reports.forEach {
            assertEquals(ArchiveInspectionStatus.INVALID,
                assertThrows(IsolatedInspectionException::class.java) { parse(it) }.status)
        }
    }

    @Test fun cancellationIsNotTranslatedToInvalid() {
        assertThrows(CancellationException::class.java) {
            parseIsolatedSiftReport(normal, 1, true, 64) { throw CancellationException() }
        }
    }
}
