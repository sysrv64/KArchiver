package com.kerneldroid.karchiver.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewJsonParserTest {

    @Test
    fun parsesEmptyAndDefaultFields() {
        val empty = parsePreviewJson("{}")
        assertFalse(empty.encrypted)
        assertTrue(empty.entries.isEmpty())

        val nullEntries = parsePreviewJson("""{"encrypted": true, "entries": null}""")
        assertTrue(nullEntries.encrypted)
        assertTrue(nullEntries.entries.isEmpty())

        val sparse = parsePreviewJson("""{"entries": [{}]}""")
        assertEquals(1, sparse.entries.size)
        assertEquals(
            PreviewEntry(name = "", size = 0L, isDir = false, encrypted = false, modified = 0L, mode = 0),
            sparse.entries[0]
        )
    }

    @Test
    fun parsesEscapesUnicodeSurrogatesAndUnknownNestedFields() {
        val json = """
            {
              "extraTop": {"nested": [1, 2, {"k": "v"}]},
              "encrypted": true,
              "entries": [
                {
                  "mode": 420,
                  "unknown": [true, false, null, "skip\"me"],
                  "name": "dir/\"quote\"\\slash\/\b\f\n\r\t_\u0410\uD83D\uDE00.txt",
                  "size": 1234567890123,
                  "isDir": false,
                  "encrypted": true,
                  "modified": 1700000000000
                },
                {
                  "name": "folder/",
                  "isDir": true,
                  "size": "42",
                  "encrypted": "false"
                }
              ],
              "trailing": 99
            }
        """.trimIndent()

        val listing = parsePreviewJson(json)
        assertTrue(listing.encrypted)
        assertEquals(2, listing.entries.size)
        assertEquals(
            "dir/\"quote\"\\slash/\b\u000C\n\r\t_\u0410\uD83D\uDE00.txt",
            listing.entries[0].name
        )
        assertEquals(1234567890123L, listing.entries[0].size)
        assertFalse(listing.entries[0].isDir)
        assertTrue(listing.entries[0].encrypted)
        assertEquals(1700000000000L, listing.entries[0].modified)
        assertEquals(420, listing.entries[0].mode)

        assertEquals("folder/", listing.entries[1].name)
        assertTrue(listing.entries[1].isDir)
        assertEquals(42L, listing.entries[1].size)
        assertFalse(listing.entries[1].encrypted)
    }

    @Test
    fun parsesLargeTenThousandEntryListing() {
        val sb = StringBuilder(1_000_000)
        sb.append("""{"encrypted":false,"entries":[""")
        val count = 10_000
        for (i in 0 until count) {
            if (i > 0) sb.append(',')
            sb.append("""{"name":"dir/file_""")
                .append(i)
                .append(""".bin","size":""")
                .append(i * 17L)
                .append(""","isDir":""")
                .append(i % 10 == 0)
                .append(""","encrypted":false,"modified":1700000000,"mode":420}""")
        }
        sb.append("]}")

        val listing = parsePreviewJson(sb.toString())
        assertFalse(listing.encrypted)
        assertEquals(count, listing.entries.size)
        assertEquals("dir/file_0.bin", listing.entries[0].name)
        assertTrue(listing.entries[0].isDir)
        assertEquals("dir/file_9999.bin", listing.entries[9999].name)
        assertEquals(9999L * 17L, listing.entries[9999].size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMalformedJson() {
        parsePreviewJson("""{"entries": [""")
    }
}
