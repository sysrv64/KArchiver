package com.kerneldroid.karchiver.data.search

import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Test orchestration at the exact JNI JSON boundary. Rust tests exercise real file decoders separately. */
class SiftArchiveScannerTest {
    private val entries = listOf("docs/Manual.txt", "logs/report.md", "media/raw.bin")

    private fun reply(request: JSONObject, truncated: Boolean = false): String {
        val index = JSONArray()
        if (request.getBoolean("includeIndex")) for (name in entries)
            index.put(JSONObject().put("name", name).put("size", 20).put("mtimeMs", 3000))
        val hits = JSONArray()
        val needles = request.getJSONArray("needles")
        for (i in 0 until needles.length()) {
            val n = needles.getString(i)
            if (n in listOf("first", "second")) {
                val hit = if (n == "first") entries[0] else entries[1]
                hits.put(JSONObject().put("term", i).put("line", 3).put("name", hit).put("snippet", n))
            }
        }
        return JSONObject().put("format", "ZIP").put("entries", index).put("matches", hits)
            .put("skippedEncrypted", 1).put("skippedLimit", if (truncated) 1 else 0)
            .put("truncated", truncated).put("unsupported", false).toString()
    }

    private fun fixture(test: suspend (File) -> Unit) = runBlocking {
        val file = File.createTempFile("sift-scan", ".zip")
        try { test(file) } finally { file.delete() }
    }
    private suspend fun SiftArchiveScanner.query(file: File, text: String): SiftOutcome {
        val q = parseSearchQuery(text)
        return scan(file, q, q.contentParts, SearchOptions(), null)
    }

    @Test fun contentOnlyDoesNotTransferAnUnusedIndex() = fixture { file ->
        val calls = mutableListOf<JSONObject>()
        val scanner = SiftArchiveScanner(SiftSource { _, _, _, raw -> reply(JSONObject(raw).also(calls::add)) }, SiftIndexCache())
        assertNotNull(scanner.query(file, "entryext:txt content:first").snippet)
        assertFalse(calls.single().getBoolean("includeIndex"))
    }

    @Test fun legacyTermsCanSpanEntriesAndUseOneContentCall() = fixture { file ->
        val requests = mutableListOf<JSONObject>()
        val scanner = SiftArchiveScanner(SiftSource { _, _, _, raw -> reply(JSONObject(raw).also(requests::add)) }, SiftIndexCache())
        val hit = scanner.query(file, "archive:manual archive:report content:first content:second")
        assertEquals(1, requests.size)
        assertEquals(2, requests.single().getJSONArray("needles").length())
        assertEquals("ZIP · docs/Manual.txt:3 · first", hit.snippet)
        assertEquals(1, hit.encrypted)
        assertNull(scanner.query(file, "archive:missing content:first").snippet)
        assertEquals("a cached negative metadata match must not read contents", 1, requests.size)
    }

    @Test fun modesDoNotDecodeContentsForAlreadyMatchedTermsOrNamesOnly() = fixture { file ->
        val requests = mutableListOf<JSONObject>()
        val scanner = SiftArchiveScanner(SiftSource { _, _, _, raw -> reply(JSONObject(raw).also(requests::add)) }, SiftIndexCache())
        assertNotNull(scanner.query(file, "mode:names manual").snippet)
        assertNull(scanner.query(file, "mode:names content:first").snippet)
        assertNotNull(scanner.query(file, "mode:both manual second").snippet)
        assertEquals(0, requests[0].getJSONArray("needles").length())
        assertEquals(listOf("second"), requests[1].getJSONArray("needles").let { a -> List(a.length()) { a.getString(it) } })
        assertFalse(requests[1].getBoolean("includeIndex"))
    }

    @Test fun regexSendsOnlyQualifiedPathsBeforeContentDecoding() = fixture { file ->
        val requests = mutableListOf<JSONObject>()
        val scanner = SiftArchiveScanner(SiftSource { _, _, _, raw -> reply(JSONObject(raw).also(requests::add)) }, SiftIndexCache())
        assertNotNull(scanner.query(file, """entryregex:^docs/.*\.txt$ content:first""").snippet)
        assertEquals(2, requests.size)
        assertEquals(0, requests[0].getJSONArray("needles").length())
        val candidates = requests[1].getJSONArray("candidates")
        assertEquals(1, candidates.length()); assertEquals(entries.first(), candidates.getString(0))
    }

    @Test fun indexesCannotCrossHiddenVisibilityChanges() = fixture { file ->
        val calls = mutableListOf<Boolean>()
        val scanner = SiftArchiveScanner(SiftSource { _, _, _, raw ->
            val hide = JSONObject(raw).getBoolean("hideHidden")
            calls.add(hide)
            val names = JSONArray()
            if (!hide) names.put(JSONObject().put("name", "docs/.hidden/Manual.txt"))
            JSONObject().put("format", "ZIP").put("entries", names).put("matches", JSONArray()).toString()
        }, SiftIndexCache())
        suspend fun hit(hide: Boolean) = scanner.scan(file, parseSearchQuery("archive:manual"), emptyList(),
            SearchOptions(hideHidden = hide), null).snippet
        assertNotNull(hit(false))
        assertNull(hit(true))
        assertNull(hit(true))
        assertNotNull(hit(false))
        assertEquals(listOf(false, true, false), calls)
    }

    @Test fun truncatedAndChangedIndexesAreNeverReused() = fixture { file ->
        var reads = 0
        var truncate = true
        val scanner = SiftArchiveScanner(SiftSource { _, _, _, raw -> reads++; reply(JSONObject(raw), truncate) }, SiftIndexCache())
        assertEquals(1, scanner.query(file, "archive:manual").limited)
        truncate = false
        assertNotNull(scanner.query(file, "archive:manual").snippet)
        assertNotNull(scanner.query(file, "archive:report").snippet)
        assertEquals(2, reads)
        file.appendText("changed")
        assertNotNull(scanner.query(file, "archive:report").snippet)
        assertEquals(3, reads)
    }

    @Test fun limitsCountUtf8BytesAndUnsupportedSyntaxDoesNotStartJni() = fixture { file ->
        val scanner = SiftArchiveScanner(SiftSource { _, _, _, _ -> error("unexpected read") }, SiftIndexCache())
        assertEquals(1, scanner.query(file, "content:" + "Ж".repeat(129)).limited)
        assertEquals(1, scanner.query(file, "entryregex:(a+)+").limited)
    }

    @Test fun isolatedSearchUsesOneScopedSourceForBothPassesAndNeverCachesAcrossScopes() = fixture { file ->
        var scopes = 0
        var reads = 0
        val source = object : SiftSource {
            override suspend fun scan(
                file: File, readable: Boolean, elevated: com.kerneldroid.karchiver.data.elevation.ElevatedFS?, request: String
            ): String = error("Unscoped reader must not run")
            override suspend fun <T> withScan(
                file: File, options: SearchOptions, elevated: com.kerneldroid.karchiver.data.elevation.ElevatedFS?,
                block: suspend (SiftSource) -> T
            ): T {
                scopes++
                return block(object : SiftSource {
                    override val strictReply = true
                    override suspend fun scan(
                        file: File, readable: Boolean, elevated: com.kerneldroid.karchiver.data.elevation.ElevatedFS?, request: String
                    ): String {
                        reads++
                        val response = JSONObject(reply(JSONObject(request)))
                        response.put("format", "zip")
                        response.put("skippedBinary", 0)
                        response.put("skippedCorrupt", 0)
                        response.put("scannedBytes", 20)
                        val index = response.getJSONArray("entries")
                        for (i in 0 until index.length()) index.getJSONObject(i).put("isDirectory", false)
                        return response.toString()
                    }
                })
            }
        }
        val scanner = SiftArchiveScanner(source, SiftIndexCache())
        repeat(2) {
            assertNotNull(scanner.query(file, """entryregex:^docs/.*\.txt$ content:first""").snippet)
        }
        assertEquals(2, scopes)
        assertEquals(4, reads)
    }

    @Test fun isolatedWorkerFailureIsCountedWithoutOrdinaryRetry() = fixture { file ->
        var calls = 0
        val source = object : SiftSource {
            override val strictReply = true
            override suspend fun scan(
                file: File, readable: Boolean, elevated: com.kerneldroid.karchiver.data.elevation.ElevatedFS?, request: String
            ): String {
                calls++
                throw com.kerneldroid.karchiver.data.isolation.IsolatedInspectionException(
                    com.kerneldroid.karchiver.data.isolation.ArchiveInspectionStatus.TIMEOUT
                )
            }
        }
        val outcome = SiftArchiveScanner(source, SiftIndexCache()).query(file, "content:first")
        assertNull(outcome.snippet)
        assertEquals(1, outcome.limited)
        assertEquals(1, calls)
    }

    @Test fun firstPassLimitsSurviveSecondPassResults() = fixture { file ->
        var reads = 0
        val scanner = SiftArchiveScanner(SiftSource { _, _, _, request ->
            val response = JSONObject(reply(JSONObject(request), truncated = reads++ == 0))
            response.put("skippedEncrypted", if (reads == 1) 3 else 0)
            response.toString()
        }, SiftIndexCache())
        val outcome = scanner.query(file, """entryregex:^docs/.*\.txt$ content:first""")
        assertNotNull(outcome.snippet)
        assertEquals(2, reads)
        assertEquals(1, outcome.limited)
        assertEquals(3, outcome.encrypted)
    }
}
