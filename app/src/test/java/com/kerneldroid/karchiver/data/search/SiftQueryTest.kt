package com.kerneldroid.karchiver.data.search

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class SiftQueryTest {
    @Test fun oldFiltersStillApplyToTheContainer() {
        val q = parseSearchQuery("red name:box blue archive:a a:b content:one c:two ext:zip size:>1KB")
        assertEquals(listOf("red", "box", "blue"), q.nameParts)
        assertEquals(listOf("a", "b"), q.archiveParts)
        assertEquals(listOf("one", "two"), q.contentParts)
        assertEquals(setOf("zip"), q.extensions)
        assertEquals(1001L, q.sizeMin)
        assertFalse(q.sift.hasMembers)
    }

    @Test fun explicitModeChangesOnlyUnqualifiedTerms() {
        val q = parseSearchQuery("cat mode:both name:outer archive:docs content:inside case:sensitive")
        assertEquals(listOf("outer"), q.nameParts)
        assertEquals(listOf("cat"), q.sift.modeTerms)
        assertEquals(listOf("docs"), q.archiveParts)
        assertEquals(listOf("inside"), q.contentParts)
        assertEquals(false, q.sift.namesOnly)
        assertEquals(true, q.sift.caseSensitive)
        assertEquals(true, parseSearchQuery("mode:names").sift.namesOnly)
        assertFalse(parseSearchQuery("mode:names").isEmpty)
        assertFalse(q.matches("outer.zip", "zip", false, 10, 100))
    }

    @Test fun selectorsApplyToTheSameMemberWithKnownMetadata() {
        val q = parseSearchQuery("entry:docs entry:*.txt entryext:txt,md entrymin:1KiB entrymax:2KiB entryafter:2026-02-11 entrybefore:2026-02-12")
        val accept = q.sift.memberPredicate(false)
        val m = SiftMember("Docs/Журнал.TXT", 1024, q.sift.afterMs)
        assertTrue(accept(m))
        assertTrue(accept(m.copy(size = 2048, mtimeMs = q.sift.beforeMs)))
        assertFalse(accept(m.copy(name = "hidden/Журнал.TXT")))
        assertFalse(accept(m.copy(size = 1023)))
        assertFalse(accept(m.copy(size = null)))
        assertFalse(accept(m.copy(mtimeMs = null)))
        assertFalse(accept(m.copy(mtimeMs = q.sift.beforeMs!! + 1)))
        assertFalse(accept(m.copy(isDirectory = true)))
        assertFalse(q.sift.memberPredicate(true)(m))
    }

    @Test fun slashGlobMatchesFullPathQuestionMatchesOneCodePoint() {
        val predicate = parseSearchQuery("entry:one/?-log.*").sift.memberPredicate(true)
        assertTrue(predicate(SiftMember("one/🛠-log.txt", 2, null)))
        assertFalse(predicate(SiftMember("two/🛠-log.txt", 2, null)))
        assertFalse(predicate(SiftMember("one/xx-log.txt", 2, null)))
    }

    @Test fun regexSubsetIsNonBacktrackingAndBounded() {
        val predicate = parseSearchQuery("""entryregex:^docs/[a-z]+[0-9]?\.txt$""").sift.memberPredicate(false)
        assertTrue(predicate(SiftMember("Docs/notes2.txt", 5, 1)))
        assertFalse(predicate(SiftMember("sub/docs/notes2.txt", 5, 1)))
        assertFalse(predicate(SiftMember("docs/notes23.txt", 5, 1)))
        assertTrue(SiftPattern.regex("Ж+", false)!!.matches("aжжb"))
        assertTrue(SiftPattern.regex("[^a-z]+$", true)!!.matches("abc01"))
        assertFalse(SiftPattern.regex("[^a-z]+$", true)!!.matches("01abc"))
        assertTrue(SiftPattern.regex("z*$", true)!!.matches("xyz"))
        assertFalse(SiftPattern.regex("^..$", true)!!.matches("a"))
        for (invalid in listOf("(a+)+", "a**", "a|b", "[z-a]", "x".repeat(63), """x\1"""))
            assertNull(invalid, SiftPattern.regex(invalid, false))
    }

    @Test fun lruEvictsByWeightAndHitsUpdateRecency() {
        fun key(name: String) = SiftStamp(name, 15, 70)
        val index = SiftIndex("ZIP", listOf(SiftMember("docs/a", 5, 1)))
        val c = SiftIndexCache(2, 10_000)
        c.put(key("1"), index); c.put(key("2"), index); c.get(key("1")); c.put(key("3"), index)
        assertNull(c.get(key("2"))); assertSame(index, c.get(key("1")))
        c.put(key("1"), index.copy(entries = listOf(SiftMember("z".repeat(7000), 0, null))))
        assertNull(c.get(key("1"))); assertSame(index, c.get(key("3")))
    }

    @Test fun changesToSizeOrMtimeInvalidateRealFileEvenOnSamePath() {
        val dir = Files.createTempDirectory("sift-index").toFile()
        try {
            val f = File(dir, "a.zip").apply { writeText("a") }
            val c = SiftIndexCache()
            val idx = SiftIndex("ZIP", listOf(SiftMember("old", 1, null)))
            val a = SiftStamp.read(f)!!
            c.put(a, idx); assertSame(idx, c.get(SiftStamp.read(f)!!))
            f.appendText("b")
            f.setLastModified(a.mtime)
            val b = SiftStamp.read(f)!!
            assertNull(c.get(b)); c.put(b, idx)
            assertTrue(f.setLastModified(b.mtime + 6000))
            assertNull(c.get(SiftStamp.read(f)!!))
        } finally { dir.deleteRecursively() }
    }

    @Test fun scannerRejectsMalformedUtf8ButAcceptsSplitCharactersAtProbeBoundary() {
        val scanner = ContentScanner()
        assertNull(scanner.scan(ByteArrayInputStream("needle".toByteArray() + 0xff.toByte()), "needle"))
        val payload = "x".repeat(8191) + "ж".repeat(50) + " needle"
        assertNotNull(scanner.scan(ByteArrayInputStream(payload.toByteArray()), "needle"))
    }

    @Test fun cancellationDoesNotGetSwallowedByPlainTextScanner() {
        var checks = 0
        val input = ByteArrayInputStream(ByteArray(512_000) { 'a'.code.toByte() })
        try {
            ContentScanner().scanChecked(input, listOf("needle")) {
                if (++checks >= 3) throw CancellationException()
            }
            fail("cancelled scan returned")
        } catch (_: CancellationException) { assertEquals(3, checks) }
    }
}
