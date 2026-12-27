package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MoltZipRetainedProofTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun reversibleWalCannotTurnRetainedRegularFileIntoDirectoryOrRewriteItsComment() {
        for (changeKind in listOf(true, false)) {
            val archive = File(temp.newFolder(), "archive.zip").canonicalFile
            val dest = temp.newFolder().canonicalFile
            val journal = temp.newFolder()
            val data = "authentic extracted bytes".toByteArray()
            ZipOutputStream(archive.outputStream()).use { zip ->
                for ((name, payload) in listOf("keep.bin" to byteArrayOf(), "gone.bin" to data)) {
                    zip.putNextEntry(ZipEntry(name).apply {
                        method = ZipEntry.STORED
                        size = payload.size.toLong()
                        compressedSize = size
                        crc = CRC32().apply { update(payload) }.value
                        if (name == "keep.bin") comment = "retain metadata"
                    })
                    zip.write(payload)
                    zip.closeEntry()
                }
            }
            val original = archive.readBytes()
            openDirectLowSpaceArchive(archive, true).use { src ->
                val parsed = LowSpaceZipFormat.parse(src)
                assertFalse(parsed.physicalEntries.first().isDirectory)
                val boundary = parsed.physicalEntries[1].localOffset
                val replacement = parsed.buildTrailer(1).also {
                    if (changeKind) it[38] = (it[38].toInt() or 0x10).toByte()
                    else {
                        val last = parsed.centralEntries.first().centralRecordLength - 1
                        it[last] = (it[last].toInt() xor 1).toByte()
                    }
                }
                val before = LowSpaceZipFormat.readBytes(src, boundary, replacement.size)
                val newSize = boundary + replacement.size
                val suffix = LowSpaceZipFormat.readBytes(src, newSize, (src.length - newSize).toInt())
                File(dest, "gone.bin").writeBytes(data)
                LowSpaceZipJournal(journal).saveIntent(CutIntent(
                    archive.path, dest.path, src.identity, false, boundary, src.length, newSize,
                    sha256Hex(before), sha256Hex(replacement), sha256Hex(suffix), 1, 1, 2,
                    src.length - newSize, replacement, before,
                    outputs = listOf(CutOutput("gone.bin", false, data.size.toLong(), sha256Hex(data))),
                    cumulativeOutputBytes = data.size.toLong()
                ))
            }
            val engine = LowSpaceZipEngine(journal)
            val result = engine.resumePendingJob(expectedArchive = archive, expectedDestination = dest)
            assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
            assertEquals(LowSpaceFailure.VERIFY_FAILED, (result as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(original, archive.readBytes())
            assertTrue(engine.pendingJobStatus() is LowSpacePendingStatus.Pending)
            assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(archive, dest))
            assertArrayEquals(original, archive.readBytes())
        }
    }

    @Test fun reorderedNormalizedClassicZip64RetainedRecordsRemainValid() {
        val final = MoltClassicZipTest.fixture(temp.newFolder(), "classic-split-zip64-fixture.zip")
        val dest = temp.newFolder().canonicalFile
        val journal = temp.newFolder()
        val target = MoltClassicZipAccess.open(final, true).use { src ->
            val parsed = LowSpaceZipFormat.parse(src)
            val retain = 70
            val boundary = parsed.physicalEntries[retain].localOffset
            val canonical = parsed.buildTrailer(retain)
            val retained = parsed.centralEntries.filter { it.localOffset < boundary }
            val a = retained[0].centralRecordLength
            val b = retained[1].centralRecordLength
            val reordered = canonical.copyOf()
            canonical.copyInto(reordered, 0, a, a + b)
            canonical.copyInto(reordered, b, 0, a)
            assertFalse(canonical.contentEquals(reordered))
            val before = LowSpaceZipFormat.readBytes(src, boundary, reordered.size)
            val newSize = boundary + reordered.size
            val suffix = LowSpaceZipFormat.readBytes(src, newSize, (src.length - newSize).toInt())
            val outputs = parsed.physicalEntries.drop(retain).map {
                val index = it.relativePath.removePrefix("entry-").removeSuffix(".dat").toInt()
                val data = MoltClassicZipTest.expected(index)
                File(dest, it.relativePath).writeBytes(data)
                CutOutput(it.relativePath, false, data.size.toLong(), sha256Hex(data))
            }
            val proof = src.captureCut(boundary, src.length, HeapCutWindow(reordered)) {}
            LowSpaceZipJournal(journal).saveIntent(CutIntent(
                final.path, dest.path, src.identity, false, boundary, src.length, newSize,
                sha256Hex(before), sha256Hex(reordered), sha256Hex(suffix), retain, 2, 72,
                src.length - newSize, reordered, before, outputs = outputs,
                cumulativeOutputBytes = outputs.sumOf { it.length }, classic = proof
            ))
            proof.parts.map { it.newLength }
        }
        val engine = LowSpaceZipEngine(journal)
        val paused = engine.resumePendingJob(expectedArchive = final, expectedDestination = dest,
            isCancelled = { MoltClassicZipAccess.discover(final).map(File::length) == target })
        assertTrue(paused.toString(), paused is LowSpaceRunResult.Paused)
        MoltClassicZipAccess.open(final, false).use { source ->
            val remainder = LowSpaceZipFormat.parse(source)
            assertTrue(remainder.usesZip64)
            assertEquals(70, remainder.physicalEntries.size)
            assertEquals(MoltClassicZipTest.name(1), remainder.centralEntries.first().relativePath)
        }
        val complete = engine.resumePendingJob(expectedArchive = final, expectedDestination = dest)
        assertTrue(complete.toString(), complete is LowSpaceRunResult.Completed)
        MoltClassicZipTest.verifyAll(dest)
    }
}
