package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

class MoltRarPasswordRollbackTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun memory(bytes: ByteArray) = object : RandomAccessSource {
        override val length = bytes.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
        }
        override fun close() = Unit
    }

    @Test fun oldHighWorkVisibleRarCutsRemainByteExactlyReversibleWithoutPasswordDerivation() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        // Official RAR6.24/RAR7.30 encrypted solid -s64 fixtures, 130
        // regular files. The retained first 128 files also exceed the new
        // aggregate key-work cap, but decoding is unnecessary for undo.
        for (generation in listOf(4, 5)) {
            val original = checkNotNull(javaClass.getResourceAsStream(
                "/molt/rar$generation-solid-high-kdf.rar")).use { it.readBytes() }
            val file = tmp.newFile("legacy-high-$generation.rar")
            file.writeBytes(original)
            val dest = tmp.newFolder()
            val journal = tmp.newFolder()
            val engine = LowSpaceZipEngine(journal)
            assertEquals(LowSpaceFailure.UNSUPPORTED_ENCRYPTION, engine.inspect(file, dest).failure)
            val layout = LowSpaceRarFormat.parseForRollback(memory(original), LowSpaceLimits(), null)
            val keep = 128
            assertTrue(layout.entries.size > keep)
            val boundary = layout.entries[keep].memberStartOffset
            val marker = if (layout.rar5) LowSpaceRar5.endHeader else LowSpaceRarFormat.endHeader
            val retainedBytes = original.copyOf(boundary.toInt()) + marker
            val retainedLayout = LowSpaceRarFormat.parseForRollback(memory(retainedBytes), LowSpaceLimits(), null,
                structureLimit = LowSpaceRarFormat.MAX_REPLAY_BYTES)
            assertEquals(keep, retainedLayout.entries.size)
            assertEquals(LowSpaceFailure.UNSUPPORTED_ENCRYPTION, assertThrows(LowSpaceException::class.java) {
                LowSpaceRarFormat.parse(memory(retainedBytes), LowSpaceLimits())
            }.failure)
            // This is the old v5 retained-history domain with its exact
            // original main-header proof and empty retained replay interval.
            val headerBytes = (if (layout.rar5) LowSpaceRar5.PREFIX_SIZE else LowSpaceRarFormat.PREFIX_SIZE).toInt()
            val historyStart = boundary
            val headerSha = sha256Hex(original.copyOf(headerBytes))
            val historySha = sha256Hex(
                "RAR-history-v5:$headerBytes:$historyStart:$boundary:$headerSha:${sha256Hex(byteArrayOf())}:${retainedLayout.rarStructureSha}"
                    .toByteArray(Charsets.US_ASCII)
            )
            val newSize = boundary + marker.size
            val before = original.copyOfRange(boundary.toInt(), newSize.toInt())
            val removed = layout.entries.drop(keep)
            val outputs = removed.map { entry ->
                // Undo must not depend on published plaintext (which might
                // already be removed by the time the user chooses rollback).
                CutOutput(entry.relativePath, entry.isDirectory, entry.size,
                    if (entry.isDirectory) "" else sha256Hex(ByteArray(entry.size.toInt())))
            }
            LowSpaceZipJournal(journal).saveIntent(CutIntent(
                archivePath = file.canonicalPath, destDir = dest.canonicalPath,
                sourceId = directNamedIdentity(file).toString(), deleteEmptyZip = false,
                boundary = boundary, oldSize = original.size.toLong(), newSize = newSize,
                oldFileSha = sha256Hex(before), newFileSha = sha256Hex(marker),
                suffixSha = sha256Hex(original.copyOfRange(newSize.toInt(), original.size)),
                remainingEntries = keep, filesDone = removed.count { !it.isDirectory },
                filesTotal = layout.entries.count { !it.isDirectory },
                reclaimedBytes = original.size - newSize, patch = marker, oldPatch = before,
                formatKind = LowSpaceFormatKind.RAR, outputs = outputs,
                historySha = historySha, historyStart = historyStart, historyHeaderBytes = headerBytes,
                cumulativeOutputBytes = outputs.sumOf { it.length }
            ))
            RandomAccessFile(file, "rw").use {
                it.seek(boundary)
                it.write(marker, 0, 3)
            }
            val stranded = file.readBytes()
            assertTrue(engine.resumePendingJob(expectedArchive = file, expectedDestination = dest,
                password = "fixture-key".toCharArray()) is LowSpaceRunResult.Failed)
            assertArrayEquals(stranded, file.readBytes())
            assertNotNull(engine.loadPendingJob())
            assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(file, dest))
            assertArrayEquals(original, file.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
            assertNull(engine.loadPendingJob())
        }
    }
}
