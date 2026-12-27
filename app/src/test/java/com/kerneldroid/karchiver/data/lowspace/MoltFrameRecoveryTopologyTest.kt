package com.kerneldroid.karchiver.data.lowspace

import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MoltFrameRecoveryTopologyTest {
    @get:Rule val tmp = TemporaryFolder()

    // Independent command-line encoded fixtures already exercised by the
    // regular frame tests. These tests exercise old-size WAL redo, not fresh
    // extraction or merely a projected empty frame.
    private val wrapped = mapOf(
        LowSpaceFormatKind.TAR_GZ to "1f8b0800000000000003edd3410a82501006608fd20d1479e6798284044930a5eb37b50a772e9e167cdf6686c7c0cce2fde3bd2b72abc239a54f0deb1a9aaffefd1ed3a93855d92f0bcb63be4cb1728f5d3fe8d60dc378f4111ce6da4fe5fcccfb03b6e7bfad9b5afef720ff0000000000000000ffed05f2916f1600280000",
        LowSpaceFormatKind.TAR_BZ2 to "425a6839314159265359bde9c19500008ffb80c98000204000d780002266659e800848200074129468681a34d0d1a647a82494c81a6400003edf3803873000cf49088c78262a0b4b0aca4421806573860230a810841820c1b0c4208f1cd1a5413167214f22508ad64a87aa29f28fd8440fc5dc914e14242f7a706540",
        LowSpaceFormatKind.TAR_XZ to "fd377a585a000004e6d6b44604c07580502101160000000000000000f52e2139e027ff006d5d00379b88cc531a1adbc2394edd512a7a1f54b01993fce3e3238fe455f4e730a9acbe62d0e0fc04431f87e39edd275e3a72b51b27260ef6f01faa25d1e84e8e39073abdaa29ed5d1edccc25107c2f79b8ed90b8331fa7550ab6a534cdc6f4be5e2c8001eda82e319d366a012e000000000000b5064d15ef3c325d000191018050000000a0eaa9b1c467fb020000000004595a",
        LowSpaceFormatKind.TAR_ZST to "28b52ffd0458fd0200f4026f6e65003030303036343430303030303035000034002030757374617200303068656c6c6f6469722f7477373235321000fd9febc15850d103e4086c0131550aa8807935943a7354089ee10abc314351b503228041031c2b97e9091001d569597f",
        LowSpaceFormatKind.TAR_LZ4 to "04224d186440a7970000004f6f6e650001004d713030303036343408003c30303008004430303035140000010011002e004f3400203099004d0001007f757374617200306c00520f0100805f68656c6c6f9800800f9200ff566f6469722f747702024b00d5030f00041b4f373235320004ffffff560f6705ff550f6601ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff9f50000000000000000000670ed540"
    )

    private val standalone = mapOf(
        LowSpaceFormatKind.GZIP to "1f8b08000000000002030bc849cccc53482b4acc4d552848acccc94f4ce10200d15837d314000000",
        LowSpaceFormatKind.BZIP2 to "425a6839314159265359885e2fed000001d3800010400040002727d0202000314c0001469919a4f28e39bb04821ad32984ff177245385090885e2fed",
        LowSpaceFormatKind.XZ to "fd377a585a000004e6d6b4460200210116000000742fe5a3010013506c61696e206672616d65207061796c6f61640a00f3c7a658be63fa8c00012c14f80a6d031fb6f37d010000000004595a",
        LowSpaceFormatKind.LZ4 to "04224d186c4014000000000000004d14000080506c61696e206672616d65207061796c6f61640a00000000be9f6151",
        LowSpaceFormatKind.ZSTD to "28b52ffd0458b100004d6f6c74205a7374616e64617264207061796c6f616449bfe860"
    )

    private data class Fixture(val archive: File, val dest: File, val journal: File,
                               val kind: LowSpaceFormatKind, val original: ByteArray) {
        fun engine() = LowSpaceZipEngine(journal)
    }

    private fun fixture(kind: LowSpaceFormatKind, bytes: ByteArray): Fixture {
        val archive = File(tmp.newFolder(), if (kind.standaloneFrame) "payload.frame" else "fixture.tar.frame")
            .canonicalFile.apply { writeBytes(bytes) }
        return Fixture(archive, tmp.newFolder().canonicalFile, tmp.newFolder(), kind, bytes)
    }

    private fun publish(f: Fixture, name: String, bytes: ByteArray): CutOutput {
        File(f.dest, name).apply {
            parentFile!!.mkdirs()
            outputStream().use { it.write(bytes); it.fd.sync() }
        }
        return CutOutput(name, false, bytes.size.toLong(), sha256Hex(bytes))
    }

    private fun save(f: Fixture, outputs: List<CutOutput>, count: Int): String {
        val patch = checkNotNull(MoltFrame.trailer(f.kind))
        val before = f.original.copyOf(patch.size)
        val intent = CutIntent(f.archive.path, f.dest.path, directNamedIdentity(f.archive).toString(),
            false, 0, f.original.size.toLong(), patch.size.toLong(), sha256Hex(before), sha256Hex(patch),
            sha256Hex(f.original.copyOfRange(patch.size, f.original.size)), 0, count, count,
            (f.original.size - patch.size).toLong(), patch, before, f.kind, outputs,
            cumulativeOutputBytes = outputs.sumOf { it.length })
        return LowSpaceZipJournal(f.journal).saveIntent(intent)
    }

    private fun refuse(f: Fixture, generation: String, expected: LowSpaceFailure) {
        val before = f.archive.readBytes()
        val result = f.engine().resumePendingJob(expectedGeneration = generation)
        assertEquals(result.toString(), expected, (result as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(before, f.archive.readBytes())
        assertEquals(generation, f.engine().loadPendingJob()?.journalGeneration)
    }

    private fun finishTorn(f: Fixture, generation: String, count: Int) {
        val patch = checkNotNull(MoltFrame.trailer(f.kind))
        RandomAccessFile(f.archive, "rw").use { it.write(patch, 0, patch.size / 2); it.fd.sync() }
        val result = f.engine().resumePendingJob(expectedGeneration = generation)
        assertEquals(result.toString(), count, (result as LowSpaceRunResult.Completed).filesExtracted)
        assertArrayEquals(patch, f.archive.readBytes())
        assertEquals(LowSpacePendingStatus.None, f.engine().pendingJobStatus())
    }

    @Test fun allWrappedCodecsRequireEveryOriginalMemberAndExactPayloadBeforeRedo() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        for ((kind, hex) in wrapped) {
            val bytes = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val omitted = fixture(kind, bytes)
            refuse(omitted, save(omitted, listOf(publish(omitted, "one", "hello".toByteArray())), 2),
                LowSpaceFailure.JOURNAL_CORRUPT)
            val wrong = fixture(kind, bytes)
            refuse(wrong, save(wrong, listOf(publish(wrong, "one", "WRONG".toByteArray()),
                publish(wrong, "dir/two", "hello".toByteArray())), 2), LowSpaceFailure.VERIFY_FAILED)
            val valid = fixture(kind, bytes)
            finishTorn(valid, save(valid, listOf(publish(valid, "one", "hello".toByteArray()),
                publish(valid, "dir/two", "hello".toByteArray())), 2), 2)
        }
    }

    @Test fun allStandaloneCodecsRequireExactSelectedBasenameAndDecodedDigestBeforeRedo() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        for ((kind, hex) in standalone) {
            val bytes = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val payload = if (kind == LowSpaceFormatKind.ZSTD) "Molt Zstandard payload".toByteArray()
                else "Plain frame payload\n".toByteArray()
            val name = fixture(kind, bytes)
            refuse(name, save(name, listOf(publish(name, "different", payload)), 1), LowSpaceFailure.JOURNAL_CORRUPT)
            val wrong = fixture(kind, bytes)
            val modified = payload.clone().apply { this[0] = (this[0].toInt() xor 1).toByte() }
            refuse(wrong, save(wrong, listOf(publish(wrong, "payload", modified)), 1), LowSpaceFailure.VERIFY_FAILED)
            val valid = fixture(kind, bytes)
            finishTorn(valid, save(valid, listOf(publish(valid, "payload", payload)), 1), 1)
        }
    }
}
