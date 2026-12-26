package com.kerneldroid.karchiver.data.lowspace

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.GZIPInputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MoltTarRecoveryTopologyTest {
    @get:Rule val tmp = TemporaryFolder()

    private data class Fixture(val archive: File, val dest: File, val journal: File, val original: ByteArray) {
        fun engine() = LowSpaceZipEngine(journal)
    }

    private fun header(name: String, size: Int, directory: Boolean = false): ByteArray {
        val bytes = ByteArray(512)
        name.toByteArray().copyInto(bytes)
        "0000644\u0000".toByteArray().copyInto(bytes, 100)
        "0000000\u0000".toByteArray().copyInto(bytes, 108)
        "0000000\u0000".toByteArray().copyInto(bytes, 116)
        ("%011o".format(size) + "\u0000").toByteArray().copyInto(bytes, 124)
        "00000000000\u0000".toByteArray().copyInto(bytes, 136)
        bytes[156] = if (directory) '5'.code.toByte() else '0'.code.toByte()
        "ustar\u000000".toByteArray().copyInto(bytes, 257)
        bytes.fill(' '.code.toByte(), 148, 156)
        ("%06o".format(bytes.sumOf { it.toInt() and 0xFF }) + "\u0000 ").toByteArray().copyInto(bytes, 148)
        return bytes
    }

    private fun tar(members: List<Pair<String, ByteArray?>>): ByteArray = ByteArrayOutputStream().apply {
        for ((name, payload) in members) {
            write(header(name, payload?.size ?: 0, directory = payload == null))
            if (payload != null) {
                write(payload)
                if (payload.size % 512 != 0) write(ByteArray(512 - payload.size % 512))
            }
        }
        write(ByteArray(1024))
    }.toByteArray()

    private fun fixture(bytes: ByteArray = tar(listOf("first" to "first".toByteArray(), "second" to "second".toByteArray()))): Fixture {
        val dir = tmp.newFolder()
        return Fixture(File(dir, "fixture.tar").canonicalFile.apply { writeBytes(bytes) },
            tmp.newFolder().canonicalFile, tmp.newFolder(), bytes)
    }

    private fun publish(f: Fixture, name: String, bytes: ByteArray): CutOutput {
        File(f.dest, name).apply {
            parentFile!!.mkdirs()
            outputStream().use { it.write(bytes); it.fd.sync() }
        }
        return CutOutput(name, false, bytes.size.toLong(), sha256Hex(bytes))
    }

    private fun save(f: Fixture, outputs: List<CutOutput>, remaining: Int = 0, done: Int = 2,
                     boundary: Int = 0, patch: ByteArray = ByteArray(1024), total: Int = 2): String {
        val newSize = boundary + patch.size
        val before = f.original.copyOfRange(boundary, newSize)
        val intent = CutIntent(f.archive.path, f.dest.path, directNamedIdentity(f.archive).toString(),
            false, boundary.toLong(), f.original.size.toLong(), newSize.toLong(), sha256Hex(before),
            sha256Hex(patch), sha256Hex(f.original.copyOfRange(newSize, f.original.size)),
            remaining, done, total, (f.original.size - newSize).toLong(), patch, before,
            formatKind = LowSpaceFormatKind.TAR, outputs = outputs,
            cumulativeOutputBytes = outputs.sumOf { it.length })
        return LowSpaceZipJournal(f.journal).saveIntent(intent)
    }

    private fun assertRefusal(f: Fixture, generation: String, failure: LowSpaceFailure) {
        val before = f.archive.readBytes()
        val outputBefore = f.dest.walkTopDown().filter { it.isFile }.associate { it.path to it.readBytes() }
        val result = f.engine().resumePendingJob(expectedGeneration = generation)
        assertEquals(result.toString(), failure, (result as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(before, f.archive.readBytes())
        outputBefore.forEach { (path, bytes) -> assertArrayEquals(bytes, File(path).readBytes()) }
        assertEquals(generation, f.engine().loadPendingJob()?.journalGeneration)
    }

    @Test fun validChecksumCannotOmitRemovedTarMemberOrSubstituteItsPath() {
        for (substitute in listOf(false, true)) {
            val f = fixture()
            val outputs = mutableListOf(publish(f, "first", "first".toByteArray()))
            if (substitute) outputs += publish(f, "other", "second".toByteArray())
            val generation = save(f, outputs)
            assertRefusal(f, generation, LowSpaceFailure.JOURNAL_CORRUPT)
            assertArrayEquals(f.original, f.archive.readBytes())
            // Exact undo is still available regardless of output proof.
            assertEquals(LowSpaceRecoveryResult.RolledBack,
                f.engine().rollbackPendingCut(f.archive, f.dest, generation))
            assertArrayEquals(f.original, f.archive.readBytes())
            assertEquals(LowSpacePendingStatus.None, f.engine().pendingJobStatus())
        }
    }

    @Test fun sameNameAndLengthWrongPayloadOrRetainedDataBoundaryCannotAuthorizeRedo() {
        val wrong = fixture()
        val generation = save(wrong, listOf(publish(wrong, "first", "WRONG".toByteArray()),
            publish(wrong, "second", "second".toByteArray())))
        assertRefusal(wrong, generation, LowSpaceFailure.VERIFY_FAILED)

        val partial = fixture()
        // This would turn the retained first payload into zeroes while
        // leaving one parseable member in the projected TAR.
        val insideData = save(partial, listOf(publish(partial, "second", "second".toByteArray())),
            remaining = 1, done = 1, boundary = 512, patch = ByteArray(1536))
        assertRefusal(partial, insideData, LowSpaceFailure.JOURNAL_CORRUPT)
    }

    @Test fun exactDirectoryProofsAreRequiredAndDuplicateDirectoryHeadersReuseOneProof() {
        val members = listOf("root/" to null, "root/" to null, "root/a" to "A".toByteArray())
        val missing = fixture(tar(members))
        val generation = save(missing, listOf(publish(missing, "root/a", "A".toByteArray())), done = 1, total = 1)
        assertRefusal(missing, generation, LowSpaceFailure.JOURNAL_CORRUPT)
        val valid = fixture(tar(members))
        val exact = save(valid, listOf(CutOutput("root", true, 0, ""),
            publish(valid, "root/a", "A".toByteArray())), done = 1, total = 1)
        val done = valid.engine().resumePendingJob(expectedGeneration = exact) as LowSpaceRunResult.Completed
        assertEquals(1, done.filesExtracted)
        assertArrayEquals(ByteArray(1024), valid.archive.readBytes())
        assertEquals("A", File(valid.dest, "root/a").readText())
    }

    @Test fun oldSizeTornSparseTarMustMatchEveryLogicalHoleByteBeforeCut() {
        val original = GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/molt/pax-01-sparse.tar.gz")))
            .use { it.readBytes() }
        val files = mapOf(
            "payload.dat" to ByteArray(3 * 1024 * 1024 + 37).apply {
                fill('A'.code.toByte(), 4096, 4096 + 16384)
                fill('B'.code.toByte(), 1024 * 1024 + 123, 1024 * 1024 + 123 + 16384)
            },
            "hole.bin" to ByteArray(524288),
            "nested/long-" + "x".repeat(170) + ".dat" to ByteArray(524288).apply { fill('Z'.code.toByte(), 4096, 4096 + 8192) },
            "after.txt" to "after sparse member".toByteArray()
        )
        val source = object : RandomAccessSource {
            override val length = original.size.toLong()
            override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                original.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
            }
            override fun close() = Unit
        }
        val parsed = LowSpaceTarFormat.parse(source)
        assertEquals(files.keys, parsed.entries.filterNot { it.isDirectory }.map { it.relativePath }.toSet())
        for (wrongHole in listOf(true, false)) {
            val f = fixture(original)
            val outputs = parsed.entries.filterNot { it.isDirectory && it.relativePath.isEmpty() }
                .associateBy { it.relativePath }.values.map { member ->
                    if (member.isDirectory) {
                        File(f.dest, member.relativePath).mkdirs()
                        CutOutput(member.relativePath, true, 0, "")
                    } else {
                        val bytes = files.getValue(member.relativePath).copyOf()
                        if (wrongHole && member.relativePath == "hole.bin") bytes[123] = 1
                        publish(f, member.relativePath, bytes)
                    }
                }
            val generation = save(f, outputs, done = files.size, total = files.size)
            RandomAccessFile(f.archive, "rw").use { it.write(ByteArray(733)); it.fd.sync() }
            if (wrongHole) {
                assertRefusal(f, generation, LowSpaceFailure.VERIFY_FAILED)
                assertEquals(LowSpaceRecoveryResult.RolledBack,
                    f.engine().rollbackPendingCut(f.archive, f.dest, generation))
                assertArrayEquals(original, f.archive.readBytes())
            } else {
                val complete = f.engine().resumePendingJob(expectedGeneration = generation) as LowSpaceRunResult.Completed
                assertEquals(files.size, complete.filesExtracted)
                files.forEach { (name, bytes) -> assertArrayEquals(bytes, File(f.dest, name).readBytes()) }
                assertArrayEquals(ByteArray(1024), f.archive.readBytes())
                assertEquals(LowSpacePendingStatus.None, f.engine().pendingJobStatus())
            }
        }
    }
}
