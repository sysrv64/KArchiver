package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

class MoltNativeRar5RecoveryProofTest {
    @get:Rule val tmp = TemporaryFolder()

    private enum class Profile(val resource: String, val capacity: Int) {
        STORE("native-rar5-store-volumes.bin", 4096),
        COMPRESSED("native-rar5-compressed-volumes.bin", 16384),
        BLAKE2SP("native-rar5-hash-compressed.bin", 16384)
    }

    private fun name(i: Int) = "item-${i.toString().padStart(2, '0')}.bin"
    private fun payload(profile: Profile, i: Int): ByteArray {
        val prefix = if (profile == Profile.STORE) "Molt native RAR volume" else "Molt native compressed volume"
        val count = if (profile == Profile.STORE) 64 else 196
        val random = (0 until count).flatMap { j ->
            MessageDigest.getInstance("SHA-256").digest("$prefix $i:$j".toByteArray()).asIterable()
        }.toByteArray()
        return if (profile == Profile.STORE) random else
            random + "Native RAR5 split compressed member proof.\n".repeat(100).toByteArray().copyOf(8192 - random.size)
    }

    private data class Setup(
        val source: File, val parts: List<File>, val original: List<ByteArray>,
        val identities: List<DirectSourceIdentity>, val journal: File, val output: File, val intent: CutIntent
    )

    private fun pending(profile: Profile, substitute: Boolean, omit: Boolean, torn: Boolean): Setup {
        val bytes = checkNotNull(javaClass.getResourceAsStream("/molt/${profile.resource}")).use { it.readBytes() }
        val directory = tmp.newFolder()
        val parts = (bytes.indices step profile.capacity).mapIndexed { i, offset ->
            File(directory, "archive.part${(i + 1).toString().padStart(2, '0')}.rar").apply {
                writeBytes(bytes.copyOfRange(offset, minOf(bytes.size, offset + profile.capacity)))
            }
        }
        val original = parts.map(File::readBytes)
        val identities = parts.map(::directNamedIdentity)
        val source = parts.first()
        val journal = tmp.newFolder()
        val output = tmp.newFolder()
        val intent = MoltSplitArchiveAccess.open(source, true).use { access ->
            val layout = MoltRar5Volumes.parse(access, profile.capacity.toLong(), LowSpaceLimits())
            val remaining = 40
            val marker = MoltRar5Volumes.endHeader
            val boundary = layout.entries[remaining].memberStartOffset
            val oldSize = access.length
            val newSize = boundary + marker.size
            val outputs = layout.entries.drop(remaining).mapNotNull { member ->
                if (omit && member.relativePath == name(69)) return@mapNotNull null
                val index = member.relativePath.substring(5, 7).toInt()
                val data = payload(profile, index)
                if (substitute && index == 69) data[0] = (data[0].toInt() xor 0x40).toByte()
                FileOutputStream(File(output, member.relativePath)).use { out -> out.write(data); out.fd.sync() }
                // Simulate a durable but internally self-consistent *wrong*
                // outcome proof, not merely a missing file or a bad digest.
                CutOutput(member.relativePath, false, data.size.toLong(), sha256Hex(data))
            }
            val oldPatch = LowSpaceZipFormat.readBytes(access, boundary, marker.size)
            val suffix = LowSpaceZipFormat.readBytes(access, newSize, (oldSize - newSize).toInt())
            CutIntent(archivePath = source.absolutePath, destDir = output.absolutePath, sourceId = access.identity,
                deleteEmptyZip = false, boundary = boundary, oldSize = oldSize, newSize = newSize,
                oldFileSha = sha256Hex(oldPatch), newFileSha = sha256Hex(marker), suffixSha = sha256Hex(suffix),
                remainingEntries = remaining, filesDone = outputs.size, filesTotal = 70, reclaimedBytes = oldSize - newSize,
                patch = marker, oldPatch = oldPatch, formatKind = LowSpaceFormatKind.RAR, outputs = outputs,
                cumulativeOutputBytes = outputs.sumOf { it.length }, split = access.captureCut(oldSize, newSize) {})
        }
        LowSpaceZipJournal(journal).saveIntent(intent)
        if (torn) MoltSplitArchiveAccess.open(source, true).use { access ->
            access.writeFully(intent.boundary, intent.patch, 0, 4)
            access.sync()
        }
        return Setup(source, parts, original, identities, journal, output, intent)
    }

    private fun assertBytes(setup: Setup, bytes: List<ByteArray>) {
        assertEquals(setup.identities, setup.parts.map(::directNamedIdentity))
        setup.parts.forEachIndexed { i, part -> assertArrayEquals(part.name, bytes[i], part.readBytes()) }
    }

    @Test fun oldSizeRedoRejectsSubstitutedSameLengthPayloadForAllNativeVolumeProfiles() {
        assumeTrue(RustBridge.isLoaded())
        for (profile in Profile.entries) {
            val setup = pending(profile, substitute = true, omit = false, torn = profile != Profile.STORE)
            val before = setup.parts.map(File::readBytes)
            val outputBefore = File(setup.output, name(69)).readBytes()
            val engine = LowSpaceZipEngine(setup.journal)
            val result = engine.resumePendingJob(expectedArchive = setup.source, expectedDestination = setup.output)
            assertTrue("$profile: $result", result is LowSpaceRunResult.Failed)
            assertEquals("$profile: $result", LowSpaceFailure.VERIFY_FAILED, (result as LowSpaceRunResult.Failed).failure)
            assertTrue(result.detail.orEmpty().contains("removed payload"))
            assertBytes(setup, before)
            assertArrayEquals(outputBefore, File(setup.output, name(69)).readBytes())
            // A reversible old-size failure must not block byte-exact rollback.
            val rollback = engine.rollbackPendingCut(setup.source, setup.output)
            assertTrue("$profile: $rollback", rollback is LowSpaceRecoveryResult.RolledBack)
            assertBytes(setup, setup.original)
        }
    }

    @Test fun oldSizeRedoRejectsMissingOmittedMemberProofBeforeTruncating() {
        val setup = pending(Profile.STORE, substitute = false, omit = true, torn = true)
        val before = setup.parts.map(File::readBytes)
        val engine = LowSpaceZipEngine(setup.journal)
        val result = engine.resumePendingJob(expectedArchive = setup.source, expectedDestination = setup.output)
        assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
        assertBytes(setup, before)
        assertTrue(engine.rollbackPendingCut(setup.source, setup.output) is LowSpaceRecoveryResult.RolledBack)
        assertBytes(setup, setup.original)
    }

    @Test fun correctlyPublishedCompressedAndHashOnlyTornOldSizeCutsStillResume() {
        assumeTrue(RustBridge.isLoaded())
        for (profile in listOf(Profile.COMPRESSED, Profile.BLAKE2SP)) {
            val setup = pending(profile, substitute = false, omit = false, torn = true)
            val result = LowSpaceZipEngine(setup.journal).resumePendingJob(
                expectedArchive = setup.source, expectedDestination = setup.output)
            assertTrue("$profile: $result", result is LowSpaceRunResult.Completed)
            assertEquals(setup.identities, setup.parts.map(::directNamedIdentity))
            assertTrue(setup.parts.drop(1).all { it.length() == 0L })
            assertEquals(70, setup.output.listFiles()!!.size)
            repeat(70) { i -> assertArrayEquals(name(i), payload(profile, i), File(setup.output, name(i)).readBytes()) }
        }
    }
}
