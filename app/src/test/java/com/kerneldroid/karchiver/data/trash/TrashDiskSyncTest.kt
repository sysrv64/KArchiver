package com.kerneldroid.karchiver.data.trash

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrashDiskSyncTest {

    @Test
    fun sidecarRoundTripPreservesUnicodeAndQuotes() {
        val root = Files.createTempDirectory("trash-meta-test").toFile()
        try {
            val entryDir = File(root, "uuid-1").apply { mkdirs() }
            val original = TrashEntry(
                id = "uuid-1",
                originalPath = "/storage/emulated/0/Docs/\"quoted\" \\ архив.zip",
                storedPath = File(entryDir, "\"quoted\" \\ архив.zip").absolutePath,
                name = "\"quoted\" \\ архив.zip",
                isDirectory = false,
                size = 4096L,
                deletedAt = 1_735_000_123_456L
            )
            assertTrue(writeTrashMetadata(entryDir, original))
            val parsed = readTrashMetadata(entryDir)
            assertNotNull(parsed)
            assertEquals(original.id, parsed!!.id)
            assertEquals(original.originalPath, parsed.originalPath)
            assertEquals(original.name, parsed.name)
            assertEquals(original.isDirectory, parsed.isDirectory)
            assertEquals(original.size, parsed.size)
            assertEquals(original.deletedAt, parsed.deletedAt)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun scanRecoversBothSidecarAndLegacyEntriesAndSkipsKnownAndNomedia() {
        val vol = Files.createTempDirectory("trash-scan-test").toFile()
        try {
            val trashRoot = File(vol, TRASH_DIR_NAME).apply { mkdirs() }
            File(trashRoot, ".nomedia").writeText("")

            // 1. Entry with sidecar (simulates post-fix trash surviving app-data wipe)
            val metaDir = File(trashRoot, "entry-with-meta").apply { mkdirs() }
            val metaPayload = File(metaDir, "report.pdf").apply { writeBytes(ByteArray(128)) }
            val metaEntry = TrashEntry(
                id = "entry-with-meta",
                originalPath = File(vol, "Download/report.pdf").absolutePath,
                storedPath = metaPayload.absolutePath,
                name = "report.pdf",
                isDirectory = false,
                size = 128L,
                deletedAt = 1_700_000_000_000L
            )
            writeTrashMetadata(metaDir, metaEntry)

            // 2. Legacy entry without sidecar (pre-fix trash after clearing app data)
            val legacyDir = File(trashRoot, "legacy-uuid-123").apply { mkdirs() }
            val legacyPayload = File(legacyDir, "old_backup.7z").apply { writeBytes(ByteArray(512)) }

            // 3. Already-indexed entry (must NOT be duplicated)
            val indexedDir = File(trashRoot, "indexed-uuid").apply { mkdirs() }
            val indexedPayload = File(indexedDir, "already.txt").apply { writeText("hi") }

            // 4. Stale empty entry dir
            val staleDir = File(trashRoot, "stale-uuid").apply { mkdirs() }

            // 5. Loose file directly in .karchiver-trash
            val looseFile = File(trashRoot, "stray.log").apply { writeText("hello") }

            val scan = scanDiskTrashEntries(
                trashRoots = listOf(vol to trashRoot),
                existingIds = setOf("indexed-uuid"),
                existingStoredPaths = setOf(indexedPayload.absolutePath),
                nowMillis = 1_735_000_000_000L
            )

            assertEquals(3, scan.recovered.size)
            val byName = scan.recovered.associateBy { it.name }

            val recMeta = byName.getValue("report.pdf")
            assertEquals("entry-with-meta", recMeta.id)
            assertEquals(File(vol, "Download/report.pdf").absolutePath, recMeta.originalPath)
            assertEquals(128L, recMeta.size)
            assertEquals(1_700_000_000_000L, recMeta.deletedAt)

            val recLegacy = byName.getValue("old_backup.7z")
            assertEquals("legacy-uuid-123", recLegacy.id)
            assertEquals(File(vol, "old_backup.7z").absolutePath, recLegacy.originalPath)
            assertEquals(legacyPayload.absolutePath, recLegacy.storedPath)
            assertEquals(512L, recLegacy.size)
            assertFalse(recLegacy.isDirectory)

            val recLoose = byName.getValue("stray.log")
            assertEquals(looseFile.absolutePath, recLoose.storedPath)
            assertEquals(File(vol, "stray.log").absolutePath, recLoose.originalPath)

            assertEquals(listOf(staleDir), scan.staleEntryDirs)
        } finally {
            vol.deleteRecursively()
        }
    }
}
