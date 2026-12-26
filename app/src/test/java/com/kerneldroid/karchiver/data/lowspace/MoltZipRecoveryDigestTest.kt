package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MoltZipRecoveryDigestTest {
    @get:Rule val temp = TemporaryFolder()

    private enum class Profile { SINGLE, RAW, CLASSIC, AES_RAW, CLASSIC_CRYPTO }
    private data class Fixture(
        val selected: File, val sourceFiles: List<File>, val destination: File, val journal: File,
        val original: List<ByteArray>, val password: String?
    )

    private fun plaintext(name: String): ByteArray = when {
        name == "payload.txt" -> "Molt AES metadata fixture\n".toByteArray()
        name.startsWith("secret-") -> {
            val i = name.removePrefix("secret-").removeSuffix(".dat").toInt()
            ByteArray(50_000 + i * 17) { (i * 41 + it * 13 + (it ushr 6) * 29).toByte() }
        }
        else -> {
            val i = name.removePrefix("entry-").removeSuffix(".dat").toInt()
            MoltClassicZipTest.expected(i)
        }
    }

    private fun ordinaryZip(): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            repeat(3) {
                val name = MoltClassicZipTest.name(it)
                zip.putNextEntry(ZipEntry(name))
                zip.write(plaintext(name))
                zip.closeEntry()
            }
        }
    }.toByteArray()

    private fun splitRaw(directory: File, bytes: ByteArray, cap: Int): File {
        bytes.asList().chunked(cap).forEachIndexed { i, part ->
            File(directory, "proof.zip.${(i + 1).toString().padStart(3, '0')}").writeBytes(part.toByteArray())
        }
        return File(directory, "proof.zip.001").canonicalFile
    }

    /**
     * Construct an otherwise authentic durable cut, but deliberately omit a
     * removed member or substitute same-length bytes and their matching SHA.
     * This models an inconsistent older/projection WAL, not a corrupted
     * checksum; verify the still-present original must authorize the cut.
     */
    private fun prepare(profile: Profile, omit: Boolean, torn: Boolean): Fixture {
        val directory = temp.newFolder()
        val selected = when (profile) {
            Profile.SINGLE -> File(directory, "proof.zip").apply { writeBytes(ordinaryZip()) }.canonicalFile
            Profile.RAW -> splitRaw(directory, ordinaryZip(), 512)
            Profile.AES_RAW -> splitRaw(directory,
                requireNotNull(javaClass.getResourceAsStream("/molt/aes-metadata.zip")).use { it.readBytes() }, 29)
            Profile.CLASSIC -> MoltClassicZipTest.fixture(directory)
            Profile.CLASSIC_CRYPTO -> MoltClassicZipTest.fixture(directory, "classic-split-protected-fixture.zip")
        }
        val sourceFiles = when (profile) {
            Profile.SINGLE -> listOf(selected)
            Profile.RAW, Profile.AES_RAW -> MoltSplitArchiveAccess.discover(selected)
            else -> MoltClassicZipAccess.discover(selected)
        }
        val original = sourceFiles.map(File::readBytes)
        val dest = temp.newFolder().canonicalFile
        val journal = temp.newFolder()
        val access: LowSpaceArchiveAccess = when (profile) {
            Profile.SINGLE -> openDirectLowSpaceArchive(selected, writable = true)
            Profile.RAW, Profile.AES_RAW -> MoltSplitArchiveAccess.open(selected, writable = true)
            else -> MoltClassicZipAccess.open(selected, writable = true)
        }
        access.use { src ->
            val parsed = LowSpaceZipFormat.parse(src)
            val retain = (parsed.physicalEntries.size - 2).coerceAtLeast(0)
            val boundary = if (retain == 0) parsed.leadingBytes else parsed.physicalEntries[retain].localOffset
            val replacement = parsed.buildTrailer(retain)
            val before = LowSpaceZipFormat.readBytes(src, boundary, replacement.size)
            val newSize = boundary + replacement.size
            val suffix = LowSpaceZipFormat.readBytes(src, newSize, (src.length - newSize).toInt())
            val removed = parsed.physicalEntries.drop(retain)
            val proofs = removed.mapIndexedNotNull { index, record ->
                assertFalse(record.isDirectory)
                if (omit && index == removed.lastIndex) return@mapIndexedNotNull null
                val bytes = plaintext(record.relativePath)
                assertEquals(record.uncompressedSize, bytes.size.toLong())
                if (!omit && index == 0) bytes[0] = (bytes[0].toInt() xor 1).toByte()
                File(dest, record.relativePath).outputStream().use { it.write(bytes); it.fd.sync() }
                CutOutput(record.relativePath, false, bytes.size.toLong(), sha256Hex(bytes))
            }
            val split = (src as? MoltSplitArchiveAccess)?.captureCut(src.length, newSize) {}
            val classic = (src as? MoltClassicZipAccess)?.captureCut(boundary, src.length, HeapCutWindow(replacement)) {}
            val intent = CutIntent(
                archivePath = selected.path, destDir = dest.path, sourceId = src.identity,
                deleteEmptyZip = false, boundary = boundary, oldSize = src.length, newSize = newSize,
                oldFileSha = sha256Hex(before), newFileSha = sha256Hex(replacement), suffixSha = sha256Hex(suffix),
                remainingEntries = retain, filesDone = removed.size, filesTotal = parsed.physicalEntries.size,
                reclaimedBytes = src.length - newSize, patch = replacement, oldPatch = before, outputs = proofs,
                cumulativeOutputBytes = proofs.sumOf { it.length }, split = split, classic = classic
            )
            LowSpaceZipJournal(journal).saveIntent(intent)
            if (torn) {
                if (classic != null) {
                    RandomAccessFile(selected, "rw").use {
                        it.seek(classic.finalOffset)
                        it.write(classic.replacement, 0, classic.replacement.size / 2)
                        it.fd.sync()
                    }
                } else {
                    src.writeFully(boundary, replacement, 0, replacement.size / 2)
                    src.sync()
                }
            }
        }
        return Fixture(selected, sourceFiles, dest, journal, original, when (profile) {
            Profile.AES_RAW -> "Molt-metadata-test"
            Profile.CLASSIC_CRYPTO -> "molt-classic-test"
            else -> null
        })
    }

    private fun assertRecoveryRefused(f: Fixture, expected: LowSpaceFailure) {
        val snapshot = f.sourceFiles.map(File::readBytes)
        val engine = LowSpaceZipEngine(f.journal)
        val result = engine.resumePendingJob(expectedArchive = f.selected, expectedDestination = f.destination,
            password = f.password?.toCharArray())
        assertTrue("Inconsistent output proof authorized irreversible mutation: $result", result is LowSpaceRunResult.Failed)
        assertEquals(expected, (result as LowSpaceRunResult.Failed).failure)
        f.sourceFiles.zip(snapshot).forEach { (file, bytes) -> assertArrayEquals(file.name, bytes, file.readBytes()) }
        assertTrue(engine.pendingJobStatus() is LowSpacePendingStatus.Pending)
        // Restoring the original is independent of incorrect output evidence.
        assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(f.selected, f.destination))
        f.sourceFiles.zip(f.original).forEach { (file, bytes) -> assertArrayEquals(file.name, bytes, file.readBytes()) }
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
    }

    @Test fun singleZipStillReversibleCutRejectsSubstitutedPlaintext() {
        assertRecoveryRefused(prepare(Profile.SINGLE, omit = false, torn = true), LowSpaceFailure.VERIFY_FAILED)
    }

    @Test fun rawSplitZipStillReversibleCutRejectsSubstitutedPlaintext() {
        assertRecoveryRefused(prepare(Profile.RAW, omit = false, torn = true), LowSpaceFailure.VERIFY_FAILED)
    }

    @Test fun classicSplitZipStillReversibleCutRejectsSubstitutedPlaintext() {
        assertRecoveryRefused(prepare(Profile.CLASSIC, omit = false, torn = true), LowSpaceFailure.VERIFY_FAILED)
    }

    @Test fun validPasswordAloneCannotAuthorizeSubstitutedAesPlaintext() {
        assertRecoveryRefused(prepare(Profile.AES_RAW, omit = false, torn = true), LowSpaceFailure.VERIFY_FAILED)
    }

    @Test fun validPasswordAloneCannotAuthorizeSubstitutedClassicZipCryptoPlaintext() {
        assertRecoveryRefused(prepare(Profile.CLASSIC_CRYPTO, omit = false, torn = true), LowSpaceFailure.VERIFY_FAILED)
    }

    @Test fun removedMemberCannotBeOmittedFromProofInAnyZipProfile() {
        for (profile in listOf(Profile.SINGLE, Profile.RAW, Profile.CLASSIC)) {
            assertRecoveryRefused(prepare(profile, omit = true, torn = true), LowSpaceFailure.JOURNAL_CORRUPT)
        }
    }
}
