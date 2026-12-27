package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

class MoltRarRecoveryOutputProofTest {
    @get:Rule val tmp = TemporaryFolder()

    private val key = "fixture-key"

    /** The old WAL contained proofs of whatever had been published, not a
     * proof that they represented every logical member being cut. */
    @Test fun reversibleRarRedoMustProveEveryActualRemovedLogicalMember() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        for (version in listOf(4, 5)) {
            for (encrypted in listOf(false, true)) {
                val fixture = "proof-rar$version-${if (encrypted) "encrypted" else "store"}"
                val original = checkNotNull(javaClass.getResourceAsStream("/molt/$fixture.rar")).use { it.readBytes() }
                val payloads = listOf("first", "second").associateWith { word ->
                    word.repeat(if (encrypted) 500 else 1).toByteArray()
                }
                for (scenario in listOf("missing", "substituted-digest", "valid", "wrong-boundary")) {
                    val directory = tmp.newFolder()
                    val archive = File(directory, "source.rar").apply { writeBytes(original) }.canonicalFile
                    val dest = File(directory, "out").apply { mkdir() }.canonicalFile
                    val wal = File(directory, "wal").apply { mkdir() }
                    val layout = openDirectLowSpaceArchive(archive, false).use {
                        LowSpaceRarFormat.parse(it, LowSpaceLimits())
                    }
                    assertEquals(payloads.keys, layout.entries.map { it.relativePath }.toSet())
                    val retained = if (scenario == "wrong-boundary") 1 else 0
                    val published = when (scenario) {
                        "missing" -> mapOf("first" to payloads.getValue("first"))
                        "substituted-digest" -> payloads + ("first" to payloads.getValue("first").clone().apply {
                            this[0] = (this[0].toInt() xor 1).toByte()
                        })
                        "wrong-boundary" -> mapOf("second" to payloads.getValue("second"))
                        else -> payloads
                    }
                    val outputs = published.map { (name, bytes) ->
                        File(dest, name).writeBytes(bytes)
                        CutOutput(name, false, bytes.size.toLong(), sha256Hex(bytes))
                    }
                    val boundary = if (retained == 0) layout.rarEmptyBoundary else layout.entries[retained].memberStartOffset + 1
                    val marker = if (layout.rar5) LowSpaceRar5.endHeader else LowSpaceRarFormat.endHeader
                    val newSize = boundary + marker.size
                    val before = original.copyOfRange(boundary.toInt(), newSize.toInt())
                    LowSpaceZipJournal(wal).saveIntent(CutIntent(
                        archivePath = archive.path, destDir = dest.path,
                        sourceId = directNamedIdentity(archive).toString(), deleteEmptyZip = false,
                        boundary = boundary, oldSize = original.size.toLong(), newSize = newSize,
                        oldFileSha = sha256Hex(before), newFileSha = sha256Hex(marker),
                        suffixSha = sha256Hex(original.copyOfRange(newSize.toInt(), original.size)),
                        remainingEntries = retained, filesDone = 2 - retained, filesTotal = 2,
                        reclaimedBytes = original.size - newSize, patch = marker, oldPatch = before,
                        formatKind = LowSpaceFormatKind.RAR, outputs = outputs,
                        cumulativeOutputBytes = published.values.sumOf { it.size.toLong() }
                    ))
                    // Simulate an interrupted trailer write, while every
                    // byte of the original is still reconstructable.
                    RandomAccessFile(archive, "rw").use {
                        it.seek(boundary)
                        it.write(marker, 0, 3)
                    }
                    val stranded = archive.readBytes()
                    val engine = LowSpaceZipEngine(wal)
                    if (scenario == "valid" && encrypted) {
                        for ((entered, failure) in listOf(null to LowSpaceFailure.PASSWORD_REQUIRED,
                            "wrong" to LowSpaceFailure.WRONG_PASSWORD)) {
                            val refused = engine.resumePendingJob(expectedArchive = archive, expectedDestination = dest,
                                password = entered?.toCharArray())
                            assertEquals(refused.toString(), failure, (refused as LowSpaceRunResult.Failed).failure)
                            assertArrayEquals(stranded, archive.readBytes())
                            assertNotNull(engine.loadPendingJob())
                        }
                    }
                    val result = engine.resumePendingJob(expectedArchive = archive, expectedDestination = dest,
                        password = if (encrypted) key.toCharArray() else null)
                    when (scenario) {
                        "valid" -> {
                            assertTrue("$fixture: $result", result is LowSpaceRunResult.Completed)
                            assertArrayEquals(original.copyOf(boundary.toInt()) + marker, archive.readBytes())
                            assertNull(engine.loadPendingJob())
                        }
                        else -> {
                            assertTrue("$fixture/$scenario: $result", result is LowSpaceRunResult.Failed)
                            val failure = (result as LowSpaceRunResult.Failed).failure
                            assertEquals(if (scenario == "substituted-digest") LowSpaceFailure.VERIFY_FAILED
                                else LowSpaceFailure.JOURNAL_CORRUPT, failure)
                            assertArrayEquals(stranded, archive.readBytes())
                            assertNotNull(engine.loadPendingJob())
                            assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(archive, dest))
                            assertArrayEquals(original, archive.readBytes())
                            assertNull(engine.loadPendingJob())
                        }
                    }
                    assertEquals(published.keys, dest.listFiles()!!.map { it.name }.toSet())
                    for ((name, bytes) in published) assertArrayEquals(bytes, File(dest, name).readBytes())
                }
            }
        }
    }
}
