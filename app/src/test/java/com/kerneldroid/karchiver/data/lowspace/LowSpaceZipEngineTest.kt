package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.text.Normalizer
import java.util.Random
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class LowSpaceZipEngineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun makeEngine(limits: LowSpaceLimits = LowSpaceLimits()) =
        LowSpaceZipEngine(tmp.newFolder("journal-${System.nanoTime()}"), limits = limits)

    @Test fun protectedZipPrefixMustVerifyBeforeAnyPlaintextBatch() {
        // Info-ZIP -X -0, two independent ZipCrypto entries.
        val protected = (
            "504b03040a00090000000000215c86a610361100000005000000030000006f6e6507f5b1729538f7233f8b5cfce4" +
            "7ee4c815504b070886a610361100000005000000504b03040a00090000000000215c4311773a1100000005000000" +
            "0300000074776f79f8a3388ab5929e3dd9211258b0335bef504b07084311773a1100000005000000504b01021e03" +
            "0a00090000000000215c86a610361100000005000000030000000000000000000000a481000000006f6e65504b01" +
            "021e030a00090000000000215c4311773a1100000005000000030000000000000000000000a4814200000074776f" +
            "504b0506000000000200020062000000840000000000"
        ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val archive = tmp.newFile("mixed.zip")
        val dest = tmp.newFolder()
        val engine = makeEngine(LowSpaceLimits(workerThreads = 2))
        val count = MoltBatchWindow.MAX_FILES
        ZipOutputStream(FileOutputStream(archive)).use { zip ->
            repeat(count) {
                zip.putNextEntry(ZipEntry("plain-$it"))
                zip.write(it)
                zip.closeEntry()
            }
        }
        // Insert both local records before the plaintext files and merge the indexes.
        val tail = archive.readBytes()
        val buffer = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
        val end = tail.size - 22
        val central = buffer.getInt(end + 16)
        var at = central
        repeat(count) {
            buffer.putInt(at + 42, buffer.getInt(at + 42) + 132)
            at += 46 + buffer.getShort(at + 28) + buffer.getShort(at + 30) + buffer.getShort(at + 32)
        }
        assertEquals(end, at)
        buffer.putShort(end + 8, (count + 2).toShort())
        buffer.putShort(end + 10, (count + 2).toShort())
        buffer.putInt(end + 12, end - central + 98)
        buffer.putInt(end + 16, central + 132)
        val bytes = protected.copyOf(132) + tail.copyOf(central) +
            protected.copyOfRange(132, 230) + tail.copyOfRange(central, tail.size)
        archive.writeBytes(bytes)
        assertTrue(engine.inspect(archive, dest).requiresPassword)
        val failed = engine.run(archive, dest, password = "bad".toCharArray())
        assertEquals(LowSpaceFailure.WRONG_PASSWORD, (failed as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(bytes, archive.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
        val result = engine.run(archive, dest, password = "molt-test".toCharArray())
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertEquals("hello", File(dest, "one").readText())
        assertEquals("world", File(dest, "two").readText())
        assertEquals(count + 2, dest.listFiles()!!.size)
    }

    @Test fun streamsBzip2AndZstdZipEntriesWithCrcVerification() {
        for (hex in listOf(
            "504b03043f0000000c000000000086a610362900000005000000030000006f6e65425a68393141592653591931653d00000081000244a000219a68334d07338bb9229c28480c98b29e80504b01023f003f0000000c000000000086a6103629000000050000000300000000000000000000000000000000006f6e65504b05060000000001000100310000004a0000000000",
            "504b03043f0000005d000000000086a610361200000005000000030000006f6e6528b52ffd045829000068656c6c6fa36d9f88504b01023f003f0000005d000000000086a6103612000000050000000300000000000000000000000000000000006f6e65504b0506000000000100010031000000330000000000"
        )) {
            val bytes = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val archive = tmp.newFile().apply { writeBytes(bytes) }
            val dest = tmp.newFolder()
            val engine = makeEngine()
            if (!LowSpaceRustBridge.isAvailable()) {
                assertFalse(engine.inspect(archive, dest).eligible)
                continue
            }
            val bad = bytes.clone().apply { this[33] = 0 }
            archive.writeBytes(bad)
            assertTrue(engine.run(archive, dest) is LowSpaceRunResult.Failed)
            assertArrayEquals(bad, archive.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
            archive.writeBytes(bytes)
            val result = engine.run(archive, dest)
            assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
            assertEquals("hello", File(dest, "one").readText())
        }
    }

    @Test fun parallelStagingJoinsAndRemovesEveryTempOnCrcFailure() {
        val entries = linkedMapOf<String, ByteArray?>()
        val random = Random(925)
        repeat(8) { entries["file-$it"] = ByteArray(128 * 1024).also(random::nextBytes) }
        val archive = tmp.newFile("parallel.zip")
        writeNestedZip(archive, entries)
        val original = archive.readBytes()
        val damaged = original.clone().apply { this[128] = (this[128].toInt() xor 1).toByte() }
        val engine = makeEngine(LowSpaceLimits(workerThreads = 4))
        val dest = tmp.newFolder()
        archive.writeBytes(damaged)
        val result = engine.run(archive, dest)
        assertEquals(LowSpaceFailure.VERIFY_FAILED, (result as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(damaged, archive.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
        archive.writeBytes(original)
        val progress = mutableListOf<Long>()
        val completed = engine.run(archive, dest, onProgress = {
            if (it.phase == LowSpacePhase.EXTRACTING) progress.add(it.bytesDone)
        })
        assertTrue(completed.toString(), completed is LowSpaceRunResult.Completed)
        assertEquals((1L..8L).map { it * 128 * 1024 }, progress)
        for ((name, bytes) in entries) assertArrayEquals(bytes, File(dest, name).readBytes())
    }

    @Test fun verifiesUnicodeAesPasswordAndAuthenticationTagBeforePublishing() {
        // zip 9.10, DEFLATE and WinZip AES-256 AE-2.
        val bytes = (
            "504b03043300010063000000210000000000230000000500000008000b0066696c652e747874019907000200" +
            "4145030800b80860c28b13ef858f05861534cd3227b34b1a92bd26e22bda8af40ece72b5801098f2504b0102" +
            "33033300010063000000210000000000230000000500000008000b000000000000000000a481000000006669" +
            "6c652e7478740199070002004145030800504b0506000000000100010041000000540000000000"
        ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val archive = tmp.newFile("protected.zip").apply { writeBytes(bytes) }
        val dest = tmp.newFolder()
        val engine = makeEngine()
        val password = "βета 🔑".toCharArray()
        assertTrue(engine.inspect(archive, dest).requiresPassword)
        val corrupt = bytes.clone().apply { this[83] = (this[83].toInt() xor 1).toByte() }
        for ((input, key) in listOf(bytes to "wrong".toCharArray(), corrupt to password)) {
            archive.writeBytes(input)
            val result = engine.run(archive, dest, password = key)
            assertEquals(LowSpaceFailure.WRONG_PASSWORD, (result as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(input, archive.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
        }
        archive.writeBytes(bytes)
        val result = engine.run(archive, dest, password = password)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertEquals("hello", File(dest, "file.txt").readText())
    }

    private fun writeNestedZip(
        target: File,
        entries: LinkedHashMap<String, ByteArray?>,
        comment: String = "",
        storeEven: Boolean = true
    ) {
        ZipOutputStream(FileOutputStream(target), StandardCharsets.UTF_8).use { zos ->
            if (comment.isNotEmpty()) zos.setComment(comment)
            var idx = 0
            for ((name, bytes) in entries) {
                val entry = ZipEntry(name)
                if (bytes == null) {
                    zos.putNextEntry(entry)
                    zos.closeEntry()
                } else {
                    if (storeEven && idx % 2 == 0) {
                        entry.method = ZipEntry.STORED
                        entry.size = bytes.size.toLong()
                        entry.compressedSize = bytes.size.toLong()
                        entry.crc = CRC32().apply { update(bytes) }.value
                    }
                    entry.comment = "entry-$idx"
                    zos.putNextEntry(entry)
                    zos.write(bytes)
                    zos.closeEntry()
                }
                idx++
            }
        }
    }

    @Test fun rejectsTrailingBytesInsideDeclaredDeflatePayloadBeforeCut() {
        val archive = tmp.newFile("suffix.zip")
        val dest = tmp.newFolder()
        writeNestedZip(archive, linkedMapOf("one" to "hello".toByteArray()), storeEven = false)
        val original = archive.readBytes()
        val end = original.size - 22
        val central = ByteBuffer.wrap(original).order(ByteOrder.LITTLE_ENDIAN).getInt(end + 16)
        val descriptor = central - 16
        val damaged = original.copyOf(descriptor) + byteArrayOf(42) + original.copyOfRange(descriptor, original.size)
        val view = ByteBuffer.wrap(damaged).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x08074b50, view.getInt(descriptor + 1))
        val packed = view.getInt(central + 1 + 20) + 1
        view.putInt(descriptor + 1 + 8, packed)
        view.putInt(central + 1 + 20, packed)
        view.putInt(end + 1 + 16, central + 1)
        archive.writeBytes(damaged)
        val engine = makeEngine()
        assertTrue(engine.inspect(archive, dest).eligible)
        val result = engine.run(archive, dest)
        assertEquals(LowSpaceFailure.VERIFY_FAILED, (result as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(damaged, archive.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
    }

    @Test fun distinguishesGnuTimesFromPosixPrefixesAndExtractsContiguousFiles() {
        val archive = tmp.newFile("variants.tar")
        val dest = tmp.newFolder()
        val gnu = buildTarHeader("first", 1, '0'.code.toByte()).apply {
            "ustar  \u0000".toByteArray().copyInto(this, 257)
            "12345670000\u0000".toByteArray().copyInto(this, 345)
            updateTarChecksum(this)
        }
        val posix = buildTarHeader("second", 1, '7'.code.toByte()).apply {
            "folder".toByteArray().copyInto(this, 345)
            updateTarChecksum(this)
        }
        archive.writeBytes(gnu + pad512(byteArrayOf(1)) + posix + pad512(byteArrayOf(2)) + ByteArray(1024))
        val result = makeEngine().run(archive, dest)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertArrayEquals(byteArrayOf(1), File(dest, "first").readBytes())
        assertArrayEquals(byteArrayOf(2), File(dest, "folder/second").readBytes())
        assertFalse(File(dest, "12345670000").exists())
    }

    private fun buildTarHeader(name: String, size: Long, typeFlag: Byte): ByteArray {
        val h = ByteArray(512)
        val nameBytes = name.toByteArray(StandardCharsets.UTF_8)
        System.arraycopy(nameBytes, 0, h, 0, minOf(nameBytes.size, 100))
        "0000644\u0000".toByteArray(StandardCharsets.US_ASCII).copyInto(h, 100)
        "0000000\u0000".toByteArray(StandardCharsets.US_ASCII).copyInto(h, 108)
        "0000000\u0000".toByteArray(StandardCharsets.US_ASCII).copyInto(h, 116)
        val sizeOct = String.format("%011o", size) + "\u0000"
        sizeOct.toByteArray(StandardCharsets.US_ASCII).copyInto(h, 124)
        "00000000000\u0000".toByteArray(StandardCharsets.US_ASCII).copyInto(h, 136)
        h[156] = typeFlag
        "ustar\u000000".toByteArray(StandardCharsets.US_ASCII).copyInto(h, 257)
        updateTarChecksum(h)
        return h
    }

    private fun updateTarChecksum(h: ByteArray) {
        h.fill(' '.code.toByte(), 148, 156)
        var sum = 0L
        for (b in h) sum += (b.toInt() and 0xFF).toLong()
        val cksum = String.format("%06o", sum) + "\u0000 "
        cksum.toByteArray(StandardCharsets.US_ASCII).copyInto(h, 148)
    }

    private fun pad512(data: ByteArray): ByteArray {
        val rem = data.size % 512
        return if (rem == 0) data else data + ByteArray(512 - rem)
    }

    private fun writeTar(target: File, entries: List<Pair<String, ByteArray>>) {
        FileOutputStream(target).use { out ->
            for ((name, data) in entries) {
                if (name.toByteArray(StandardCharsets.UTF_8).size > 99) {
                    val longBytes = name.toByteArray(StandardCharsets.UTF_8) + byteArrayOf(0)
                    out.write(buildTarHeader("././@LongLink", longBytes.size.toLong(), 'L'.code.toByte()))
                    out.write(pad512(longBytes))
                }
                out.write(buildTarHeader(name.take(99), data.size.toLong(), '0'.code.toByte()))
                out.write(pad512(data))
            }
            out.write(ByteArray(1024)) // two zero EOA blocks
        }
    }

    @Test
    fun extractsNestedFoldersUnicodeAndKeepsArchiveComment() {
        val rng = Random(42)
        val entries = linkedMapOf<String, ByteArray?>(
            "SignalRoom-0.2.0/" to null,
            "SignalRoom-0.2.0/empty-dir/" to null,
            "SignalRoom-0.2.0/.gitignore" to "build/\n.gradle/\n".toByteArray(),
            "SignalRoom-0.2.0/README.md" to "Привет мир\n".repeat(500).toByteArray(),
            "SignalRoom-0.2.0/src/main/App.kt" to ByteArray(90_000).also { rng.nextBytes(it) },
            "SignalRoom-0.2.0/docs/документ.txt" to "Unicode path test".toByteArray()
        )
        val archive = tmp.newFile("SignalRoom-0.2.0-Source.zip")
        writeNestedZip(archive, entries, comment = "GitHub source archive comment")
        val dest = tmp.newFolder("out")
        val engine = makeEngine()

        val plan = engine.inspect(archive, dest)
        assertTrue("Expected eligible: ${plan.failure} ${plan.failureDetail}", plan.eligible)
        assertTrue(plan.retainsArchiveMetadata)
        assertFalse(plan.hasExecutablePrefix)
        assertEquals(LowSpaceFormatKind.ZIP, plan.formatKind)
        assertEquals(LowSpaceStrategy.TAIL_TRUNCATE, plan.strategy)
        assertEquals(4, plan.fileCount)
        assertEquals(2, plan.dirCount)
        assertTrue(plan.lowSpaceRequiredBytes < plan.normalRequiredBytes)

        val result = engine.run(archive, dest, deleteEmptyZip = true)
        assertTrue("Expected Completed, got $result", result is LowSpaceRunResult.Completed)
        val done = result as LowSpaceRunResult.Completed
        assertEquals(4, done.filesExtracted)
        assertFalse(done.deletedEmptyZip)
        assertTrue(archive.exists())
        java.util.zip.ZipFile(archive).use { empty ->
            assertEquals(0, empty.size())
            assertEquals("GitHub source archive comment", empty.comment)
        }
        assertTrue(File(dest, "SignalRoom-0.2.0/empty-dir").isDirectory)
        for ((name, bytes) in entries) {
            if (bytes != null) {
                assertArrayEquals(name, bytes, File(dest, name).readBytes())
            }
        }
    }

    @Test
    fun extractsOver120FilesInBatchesAndKeepsValidEmptyZip() {
        val rng = Random(99)
        val entries = linkedMapOf<String, ByteArray?>()
        for (i in 0 until 120) {
            val dir = "pkg/sub${i % 6}"
            entries["$dir/file_$i.bin"] = ByteArray(1024 + i).also { rng.nextBytes(it) }
        }
        val archive = tmp.newFile("many.zip")
        writeNestedZip(archive, entries)
        val dest = tmp.newFolder("many-out")
        val engine = makeEngine()

        val result = engine.run(archive, dest, deleteEmptyZip = false)
        assertTrue("Expected Completed, got $result", result is LowSpaceRunResult.Completed)
        assertTrue(archive.exists())
        assertEquals(22L, archive.length())
        ZipFile(archive).use { zf ->
            assertEquals(0, zf.size())
        }
        for ((name, bytes) in entries) {
            assertArrayEquals(name, bytes, File(dest, name).readBytes())
        }
    }

    @Test
    fun extractsUncompressedTarWithGnuLongNameBackwardsAndDeletesEmpty() {
        val longPath = "nested/deep/" + "segment_".repeat(15) + "payload.txt"
        val aBytes = "first tar payload ".repeat(120).toByteArray()
        val bBytes = "second tar payload ".repeat(240).toByteArray()
        val archive = tmp.newFile("bundle.tar")
        writeTar(archive, listOf("dir/a.txt" to aBytes, longPath to bBytes))
        val dest = tmp.newFolder("tar-out")
        val engine = makeEngine()

        val plan = engine.inspect(archive, dest)
        assertTrue("Expected TAR eligible: ${plan.failure} ${plan.failureDetail}", plan.eligible)
        assertEquals(LowSpaceFormatKind.TAR, plan.formatKind)
        assertEquals(LowSpaceStrategy.TAIL_TRUNCATE, plan.strategy)
        assertEquals(2, plan.fileCount)

        val result = engine.run(archive, dest, deleteEmptyZip = true)
        assertTrue("Expected Completed, got $result", result is LowSpaceRunResult.Completed)
        assertFalse(archive.exists())
        assertArrayEquals(aBytes, File(dest, "dir/a.txt").readBytes())
        assertArrayEquals(bBytes, File(dest, longPath).readBytes())
    }

    @Test
    fun detectsNonZipFormatsAndStrategiesExplicitly() {
        val gz = byteArrayOf(0x1F, 0x8B.toByte(), 0x08, 0x00)
        assertEquals(LowSpaceFormatKind.TAR_GZ, LowSpaceFormatDetector.detectFrom("a.tar.gz", gz))
        assertEquals(LowSpaceFormatKind.TAR_GZ, LowSpaceFormatDetector.detectFrom("a.tgz", gz))
        val sevenZ = byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)
        assertEquals(LowSpaceFormatKind.SEVEN_Z, LowSpaceFormatDetector.detectFrom("fake.zip", sevenZ))
        val rar5 = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00)
        assertEquals(LowSpaceFormatKind.RAR, LowSpaceFormatDetector.detectFrom("pack.rar", rar5))
        val zst = byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte())
        assertEquals(LowSpaceFormatKind.TAR_ZST, LowSpaceFormatDetector.detectFrom("pack.tar.zst", zst))

        val sevenZFile = tmp.newFile("sample.7z").apply { writeBytes(sevenZ) }
        val plan = makeEngine().inspect(sevenZFile, tmp.newFolder("7z-out"))
        assertFalse(plan.eligible)
        assertEquals(LowSpaceFormatKind.SEVEN_Z, plan.formatKind)
        assertEquals(LowSpaceStrategy.UNSUPPORTED, plan.strategy)
        assertEquals(LowSpaceFailure.SOLID_ARCHIVE_UNSUPPORTED, plan.failure)
    }

    @Test
    fun winZipAes2KeyDerivationAndCtrDecryptorRoundtrip() {
        val meta = ZipAesMetadata(version = 2, strength = 3, actualMethod = 8)
        val salt = ByteArray(meta.saltBytes) { (it + 1).toByte() }
        val password = "correct-horse-battery".toCharArray()
        val plaintext = "KArchiver WinZip AE-2 test payload".toByteArray(StandardCharsets.UTF_8)

        WinZipAesCrypto.deriveKeys(password, salt, meta).use { keys ->
            assertEquals(32, keys.encKey.size)
            assertEquals(32, keys.macKey.size)
            assertEquals(2, keys.pwVerifier.size)
            assertTrue(WinZipAesCrypto.constantTimeEquals(keys.pwVerifier, keys.pwVerifier.copyOf()))

            val buf = plaintext.copyOf()
            WinZipAesCrypto.CtrDecryptor(keys.encKey).use { enc -> enc.decryptInPlace(buf, 0, buf.size) }
            assertFalse(buf.contentEquals(plaintext))
            WinZipAesCrypto.CtrDecryptor(keys.encKey).use { dec -> dec.decryptInPlace(buf, 0, buf.size) }
            assertArrayEquals(plaintext, buf)
        }
    }

    @Test
    fun rejectsTraversalReservedForbiddenAndTrailingDotPaths() {
        assertNull(LowSpaceZipFormat.sanitizeRelativePath("../escape.txt", false))
        assertNull(LowSpaceZipFormat.sanitizeRelativePath("a/../../escape.txt", false))
        assertNull(LowSpaceZipFormat.sanitizeRelativePath("/abs/path.txt", false))
        assertNull(LowSpaceZipFormat.sanitizeRelativePath("C:\\Windows\\system.ini", false))
        assertNull(LowSpaceZipFormat.sanitizeRelativePath("dir/CON.txt", false))
        assertNull(LowSpaceZipFormat.sanitizeRelativePath("bad:name.txt", false))
        assertNull(LowSpaceZipFormat.sanitizeRelativePath("bad<name>.txt", false))
        assertNull(LowSpaceZipFormat.sanitizeRelativePath("trailing.", false))
        assertNull(LowSpaceZipFormat.sanitizeRelativePath("trailing ", false))
        assertEquals("src/main/App.kt", LowSpaceZipFormat.sanitizeRelativePath("src\\main\\App.kt", false))
        assertEquals("folder/sub", LowSpaceZipFormat.sanitizeRelativePath("folder/sub/", true))
        assertEquals(".gitignore", LowSpaceZipFormat.sanitizeRelativePath(".gitignore", false))
    }

    @Test
    fun unicodeNfcCollisionKeyMatchesComposedAndDecomposedForms() {
        val nfc = Normalizer.normalize("caf\u00e9/Doc.txt", Normalizer.Form.NFC)
        val nfd = Normalizer.normalize("cafe\u0301/doc.txt", Normalizer.Form.NFD)
        assertEquals(LowSpaceZipFormat.collisionKey(nfc), LowSpaceZipFormat.collisionKey(nfd))
    }

    @Test
    fun enforcesCompressionRatioGuard() {
        val limits = LowSpaceLimits(maxCompressionRatio = 10.0, ratioCheckMinBytes = 1024L)
        var thrown: LowSpaceException? = null
        try {
            LowSpaceZipFormat.checkCompressionRatio("bomb.bin", packed = 100L, uncompressed = 10_000L, limits = limits)
        } catch (e: LowSpaceException) {
            thrown = e
        }
        assertNotNull(thrown)
        assertEquals(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, thrown!!.failure)
    }

    @Test
    fun refusesToOverwriteConflictingExistingFile() {
        val entries = linkedMapOf<String, ByteArray?>(
            "a/one.txt" to "fresh-content".toByteArray(),
            "a/two.txt" to "second-content".toByteArray()
        )
        val archive = tmp.newFile("conflict.zip")
        writeNestedZip(archive, entries)
        val dest = tmp.newFolder("conflict-out")
        val conflict = File(dest, "a/two.txt").apply {
            parentFile!!.mkdirs()
            writeText("USER DATA DO NOT CLOBBER")
        }
        val engine = makeEngine()
        val result = engine.run(archive, dest)
        assertTrue(result is LowSpaceRunResult.Failed)
        assertEquals(LowSpaceFailure.OVERWRITE_CONFLICT, (result as LowSpaceRunResult.Failed).failure)
        assertEquals("USER DATA DO NOT CLOBBER", conflict.readText())
        assertTrue(archive.exists())
    }

    @Test
    fun reusesAlreadyVerifiedFileAfterSimulatedPreCutStop() {
        val payload = "already extracted before cut".toByteArray()
        val entries = linkedMapOf<String, ByteArray?>(
            "dir/first.txt" to "first".toByteArray(),
            "dir/second.txt" to payload
        )
        val archive = tmp.newFile("reuse.zip")
        writeNestedZip(archive, entries)
        val dest = tmp.newFolder("reuse-out")
        File(dest, "dir/second.txt").apply {
            parentFile!!.mkdirs()
            writeBytes(payload)
        }
        val result = makeEngine().run(archive, dest, deleteEmptyZip = true)
        assertTrue("Expected Completed, got $result", result is LowSpaceRunResult.Completed)
        assertEquals("first", File(dest, "dir/first.txt").readText())
        assertArrayEquals(payload, File(dest, "dir/second.txt").readBytes())
    }

    @Test
    fun recoversFromMidPatchAfterRevalidatingOutputs() {
        val entries = linkedMapOf<String, ByteArray?>(
            "dir/a.txt" to "alpha".repeat(200).toByteArray(),
            "dir/b.txt" to "beta".repeat(200).toByteArray()
        )
        val archive = tmp.newFile("recover.zip")
        writeNestedZip(archive, entries)
        val dest = tmp.newFolder("recover-out")
        val journalDir = tmp.newFolder("recover-journal")
        val journal = LowSpaceZipJournal(journalDir)
        val engine = LowSpaceZipEngine(journalDir)

        val parsed = RandomAccessFile(archive, "r").use { raf ->
            LowSpaceZipFormat.parse(object : RandomAccessSource {
                override val length: Long get() = raf.length()
                override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                    raf.seek(offset); raf.readFully(buffer, dstOffset, count)
                }
                override fun close() {}
            })
        }
        val trailer = parsed.buildTrailer(1)
        val boundary = parsed.physicalEntries[1].localOffset
        val oldSize = archive.length()
        val newSize = boundary + trailer.size
        val oldPatch = ByteArray(trailer.size).also { buf ->
            RandomAccessFile(archive, "r").use { it.seek(boundary); it.readFully(buf) }
        }
        File(dest, "dir/b.txt").apply {
            parentFile!!.mkdirs()
            writeBytes(entries["dir/b.txt"]!!)
        }
        val id = "${java.nio.file.Files.getAttribute(archive.toPath(), "unix:dev")}:${java.nio.file.Files.getAttribute(archive.toPath(), "unix:ino")}"
        journal.saveIntent(
            CutIntent(
                archivePath = archive.canonicalPath,
                destDir = dest.canonicalPath,
                sourceId = id,
                deleteEmptyZip = true,
                boundary = boundary,
                oldSize = oldSize,
                newSize = newSize,
                oldFileSha = sha256Hex(oldPatch),
                newFileSha = sha256Hex(trailer),
                suffixSha = sha256Hex(archive.readBytes().copyOfRange(newSize.toInt(), oldSize.toInt())),
                remainingEntries = 1,
                filesDone = 1,
                filesTotal = 2,
                reclaimedBytes = oldSize - newSize,
                patch = trailer,
                oldPatch = oldPatch,
                formatKind = LowSpaceFormatKind.ZIP,
                outputs = listOf(CutOutput("dir/b.txt", false, entries.getValue("dir/b.txt")!!.size.toLong(),
                    sha256Hex(entries.getValue("dir/b.txt")!!)))
            )
        )
        val pendingIntent = journal.loadIntent()!!
        val originalBeforeDiscard = archive.readBytes()
        assertEquals(LowSpaceDiscardResult.Discarded, engine.discardPendingJob(archive))
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
        assertArrayEquals(originalBeforeDiscard, archive.readBytes())
        journal.saveIntent(pendingIntent)
        // Neither a second job nor a resume that selects it may consume the original cut.
        val unrelated = tmp.newFile("unrelated.zip")
        writeNestedZip(unrelated, linkedMapOf("independent.txt" to byteArrayOf(42)))
        val unrelatedBefore = unrelated.readBytes()
        assertEquals(LowSpaceFailure.JOB_PENDING,
            (engine.run(unrelated, dest) as LowSpaceRunResult.Failed).failure)
        assertEquals(LowSpaceFailure.JOB_PENDING,
            (engine.resumePendingJob(expectedArchive = unrelated) as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(unrelatedBefore, unrelated.readBytes())
        val otherDestination = tmp.newFolder("wrong-resume-out")
        assertEquals(LowSpaceFailure.JOB_PENDING,
            (engine.resumePendingJob(expectedArchive = archive, expectedDestination = otherDestination) as LowSpaceRunResult.Failed).failure)
        val beforeRecovery = archive.readBytes()
        val verifiedOutput = File(dest, "dir/b.txt")
        verifiedOutput.writeBytes(ByteArray(verifiedOutput.length().toInt()) { 9 })
        assertEquals(LowSpaceFailure.VERIFY_FAILED,
            (engine.resumePendingJob(expectedArchive = archive) as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(beforeRecovery, archive.readBytes())
        verifiedOutput.writeBytes(entries.getValue("dir/b.txt")!!)
        RandomAccessFile(archive, "rw").use { raf ->
            raf.seek(boundary)
            raf.write(trailer, 0, trailer.size / 2)
        }
        assertTrue(engine.discardPendingJob(archive) is LowSpaceDiscardResult.Refused)
        val pending = engine.loadPendingJob()
        assertNotNull(pending)
        assertEquals(LowSpaceFormatKind.ZIP, pending!!.formatKind)
        val recovered = engine.resumePendingJob()
        assertTrue("Expected Completed after recovery, got $recovered", recovered is LowSpaceRunResult.Completed)
        assertNull(engine.loadPendingJob())
        assertArrayEquals(entries["dir/a.txt"], File(dest, "dir/a.txt").readBytes())
        assertArrayEquals(entries["dir/b.txt"], File(dest, "dir/b.txt").readBytes())
    }

    @Test
    fun preservesExistingFilePublishedDuringExtraction() {
        val archive = tmp.newFile("publish.zip")
        writeNestedZip(archive, linkedMapOf("nested/file.txt" to "archive data".toByteArray()))
        val dest = tmp.newFolder("publish-out")
        val expected = archive.readBytes()
        val appeared = File(dest, "nested/file.txt")
        val result = makeEngine().run(archive, dest, onProgress = {
            if (it.phase == LowSpacePhase.EXTRACTING && it.filesDone == 1) appeared.writeText("keep me")
        })
        assertEquals(LowSpaceFailure.OVERWRITE_CONFLICT, (result as LowSpaceRunResult.Failed).failure)
        assertEquals("keep me", appeared.readText())
        assertArrayEquals(expected, archive.readBytes())
    }

    @Test
    fun cancellationDoesNotCountOrShrinkStagedOutput() {
        for (ext in listOf("zip", "tar")) {
            val archive = tmp.newFile("pause.$ext")
            val payload = ByteArray(800_000)
            if (ext == "zip") writeNestedZip(archive, linkedMapOf("nested/file.bin" to payload))
            else writeTar(archive, listOf("nested/file.bin" to payload))
            val dest = tmp.newFolder()
            val expected = archive.readBytes()
            var cancelled = false
            val events = mutableListOf<LowSpaceProgress>()
            val result = makeEngine().run(archive, dest, onProgress = {
                events += it
                if (it.phase == LowSpacePhase.EXTRACTING) cancelled = true
            }, isCancelled = { cancelled })
            assertEquals(LowSpaceRunResult.Paused(0, 1, 0), result)
            assertEquals(LowSpacePhase.PAUSED, events.last().phase)
            assertEquals(1, events.count { it.phase == LowSpacePhase.PAUSED })
            assertEquals(0L, events.last().bytesDone)
            assertEquals(0, events.last().filesDone)
            assertFalse(File(dest, "nested/file.bin").exists())
            assertArrayEquals(expected, archive.readBytes())
        }
    }

    @Test
    fun leavesAValidEmptyTarWhenKeepingTheRemainder() {
        val archive = tmp.newFile("keep.tar")
        writeTar(archive, listOf("d/a.txt" to "data".toByteArray()))
        val engine = makeEngine()
        val destination = tmp.newFolder("keep-tar-out")
        val result = engine.run(archive, destination, deleteEmptyZip = false)
        assertTrue("Expected success, got $result", result is LowSpaceRunResult.Completed)
        assertArrayEquals(ByteArray(1024), archive.readBytes())
        assertEquals("data", File(destination, "d/a.txt").readText())
        assertEquals(LowSpaceFailure.EMPTY, engine.inspect(archive, destination).failure)
    }

    @Test
    fun quarantinesUnreadableStateWithoutChangingArchiveOrOutputs() {
        val journalDir = tmp.newFolder("quarantine-journal")
        val engine = LowSpaceZipEngine(journalDir)
        val archive = tmp.newFile("quarantine.zip")
        writeNestedZip(archive, linkedMapOf("doc.txt" to "new content".toByteArray()))
        val unchanged = archive.readBytes()
        val destination = tmp.newFolder("quarantine-out")
        File(destination, "existing.txt").writeText("keep")
        val state = File(journalDir, "low-space-zip.state").apply { writeText("misplaced header") }
        val patch = File(journalDir, "low-space-zip.patch").apply { writeBytes(byteArrayOf(3, 7)) }
        val old = File(journalDir, "low-space-zip.oldpatch").apply { writeBytes(byteArrayOf(8, 9)) }
        assertTrue(engine.pendingJobStatus() is LowSpacePendingStatus.Unreadable)
        assertTrue(engine.discardPendingJob(archive) is LowSpaceDiscardResult.Refused)
        assertTrue(state.isFile)
        assertEquals(LowSpaceDiscardResult.Discarded, engine.quarantinePendingJob())
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
        val backup = journalDir.listFiles()!!.single { it.isDirectory && it.name.startsWith("low-space-quarantine-") }
        assertEquals("misplaced header", File(backup, state.name).readText())
        assertArrayEquals(byteArrayOf(3, 7), File(backup, patch.name).readBytes())
        assertArrayEquals(byteArrayOf(8, 9), File(backup, old.name).readBytes())
        assertArrayEquals(unchanged, archive.readBytes())
        assertEquals("keep", File(destination, "existing.txt").readText())
        assertTrue(engine.run(archive, destination) is LowSpaceRunResult.Completed)
    }

    @Test
    fun privateQuarantinePreservesImmutablePayloadsWithoutDuplicatingStorage() {
        val dir = tmp.newFolder()
        val archive = tmp.newFile("backup.zip")
        val dest = tmp.newFolder()
        val payload = ByteArray(8192) { (it % 19).toByte() }
        writeNestedZip(archive, linkedMapOf("x" to payload))
        val access = MemoryArchiveAccess(archive, archive.readBytes(), testDevice(dest))
        val engine = LowSpaceZipEngine(dir, archiveAccess = access)
        access.syncAction = { throw java.io.IOException("pause during cut") }
        assertTrue(engine.run(archive, dest) is LowSpaceRunResult.Failed)
        val published = listOf("low-space-zip.patch", "low-space-zip.oldpatch", "low-space-zip.state")
        val attribute = { file: File -> Files.getAttribute(file.toPath(), "unix:ino") }
        val before = published.associateWith { attribute(File(dir, it)) }
        val tmpState = File(dir, "low-space-zip.state.tmp").apply { writeText("temporary") }
        val tmpInode = attribute(tmpState)
        assertEquals(LowSpaceDiscardResult.Discarded, engine.quarantinePendingJob())
        val saved = engine.listQuarantinedJobs(archive).single()
        val folder = File(dir, saved.id)
        for ((name, inode) in before) assertEquals(inode, attribute(File(folder, name)))
        val backedTemp = File(folder, tmpState.name)
        assertEquals("temporary", backedTemp.readText())
        assertFalse(tmpInode == attribute(backedTemp))
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
        access.syncAction = {}
        assertTrue(engine.activateQuarantinedJob(saved.id, archive, dest) is LowSpaceRecoveryResult.Activated)
        assertTrue(engine.resumePendingJob() is LowSpaceRunResult.Completed)
        assertArrayEquals(payload, File(dest, "x").readBytes())
    }

    @Test
    fun ignoresPauseAfterPublicationStartsButPausesAfterCommittingTheBatch() {
        val archive = tmp.newFile("pause-at-publish.zip")
        val dest = tmp.newFolder("pause-at-publish-out")
        val entries = linkedMapOf<String, ByteArray?>()
        for (i in 0..64) entries["f$i.txt"] = "payload-$i".toByteArray()
        writeNestedZip(archive, entries)
        var cancelled = false
        val journal = tmp.newFolder("pause-commit-journal")
        val engine = LowSpaceZipEngine(journal, renameNoReplace = { staged, output ->
            Files.createLink(output.toPath(), staged.toPath())
            Files.delete(staged.toPath())
            cancelled = true
            0
        })
        val events = mutableListOf<LowSpaceProgress>()
        val result = engine.run(archive, dest, deleteEmptyZip = false, onProgress = events::add, isCancelled = { cancelled })
        assertEquals(LowSpacePhase.PAUSED, events.last().phase)
        assertEquals(1, events.count { it.phase == LowSpacePhase.PAUSED })
        assertEquals(64, events.last().filesDone)
        assertEquals((1..64).sumOf { "payload-$it".length.toLong() }, events.last().bytesDone)
        assertTrue("Expected pause at a durable batch boundary, got $result", result is LowSpaceRunResult.Paused)
        assertEquals(64, (result as LowSpaceRunResult.Paused).filesDone)
        ZipFile(archive).use { zip ->
            assertEquals(1, zip.size())
            assertNotNull(zip.getEntry("f0.txt"))
        }
        assertFalse(File(dest, "f0.txt").exists())
        assertArrayEquals(entries["f64.txt"], File(dest, "f64.txt").readBytes())

        // Simulate dialog/process state loss. The existing, already-truncated
        // WAL carries the exact actor, destination, counters and generation.
        val reopened = LowSpaceZipEngine(journal)
        val pending = reopened.loadPendingJob()!!
        val generation = requireNotNull(pending.journalGeneration)
        val remainder = archive.readBytes()
        assertEquals(dest.canonicalPath, pending.destDir)
        assertEquals(64, pending.filesDone)
        assertEquals(65, pending.filesTotal)
        assertEquals(1, pending.remainingEntries)
        assertEquals(LowSpaceFailure.JOB_PENDING, (reopened.run(archive, dest) as LowSpaceRunResult.Failed).failure)
        assertEquals(LowSpaceFailure.JOB_PENDING, (reopened.resumePendingJob(
            expectedArchive = archive, expectedDestination = tmp.newFolder(),
            expectedGeneration = generation
        ) as LowSpaceRunResult.Failed).failure)
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (reopened.rollbackPendingCut(
            archive, dest, generation
        ) as LowSpaceRecoveryResult.Refused).failure)
        assertArrayEquals(remainder, archive.readBytes())
        val completed = reopened.resumePendingJob(
            expectedArchive = archive, expectedDestination = dest, expectedGeneration = generation
        ) as LowSpaceRunResult.Completed
        assertEquals(65, completed.filesExtracted)
        assertFalse(completed.deletedEmptyZip)
        for ((name, payload) in entries) assertArrayEquals(payload, File(dest, name).readBytes())
        assertEquals(LowSpacePendingStatus.None, reopened.pendingJobStatus())
    }

    @Test
    fun nativePublicationErrorDoesNotFallBackOrShrink() {
        val archive = tmp.newFile("atomic-failure.zip")
        writeNestedZip(archive, linkedMapOf("note.txt" to "payload".toByteArray()))
        val before = archive.readBytes()
        val dest = tmp.newFolder("atomic-failure-out")
        var attempts = 0
        val engine = LowSpaceZipEngine(tmp.newFolder("atomic-failure-journal"), renameNoReplace = { _, _ ->
            attempts++
            assertEquals(LowSpacePendingStatus.Busy, engineStatusForCallback())
            3
        })
        // A second handle must see the same exclusive operation, even on this thread.
        callbackEngine = engine
        val result = engine.run(archive, dest)
        assertEquals(LowSpaceFailure.IO_ERROR, (result as LowSpaceRunResult.Failed).failure)
        assertEquals(1, attempts)
        assertFalse(File(dest, "note.txt").exists())
        assertArrayEquals(before, archive.readBytes())
    }

    private lateinit var callbackEngine: LowSpaceZipEngine
    private fun engineStatusForCallback() = callbackEngine.pendingJobStatus()

    @Test
    fun verifiesPublishedOutputAgainstDecodedBytesBeforeCut() {
        val archive = tmp.newFile("verify-before-cut.zip")
        writeNestedZip(archive, linkedMapOf("note.txt" to "abc".toByteArray()))
        val before = archive.readBytes()
        val dest = tmp.newFolder("verify-before-cut-out")
        val result = makeEngine().run(archive, dest, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) File(dest, "note.txt").writeText("xyz")
        })
        assertEquals(LowSpaceFailure.VERIFY_FAILED, (result as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(before, archive.readBytes())
    }

    @Test
    fun estimatesCopyFallbackAndUsesThePaxByteSizedPathAndOverriddenMemberSize() {
        fun record(key: String, value: String): ByteArray {
            val body = " $key=$value\n".toByteArray(StandardCharsets.UTF_8)
            var size = body.size + 1
            while (size != body.size + size.toString().length) size = body.size + size.toString().length
            return size.toString().toByteArray(StandardCharsets.US_ASCII) + body
        }
        val payload = ByteArray(8193) { 5 }
        val pathname = "папка/é.txt"
        val pax = record("path", pathname) + record("size", payload.size.toString())
        val archive = tmp.newFile("pax-override.tar")
        FileOutputStream(archive).use {
            it.write(buildTarHeader("PaxHeader", pax.size.toLong(), 'x'.code.toByte()))
            it.write(pad512(pax))
            it.write(buildTarHeader("short-name", 0, '0'.code.toByte()))
            it.write(pad512(payload))
            it.write(ByteArray(1024))
        }
        val dest = tmp.newFolder("pax-override-out")
        val engine = makeEngine()
        val plan = engine.inspect(archive, dest)
        assertTrue("Expected PAX TAR eligible, got $plan", plan.eligible)
        assertTrue(plan.copyFallbackRequiredBytes > plan.lowSpaceRequiredBytes)
        assertEquals(8193L, plan.totalUncompressedBytes)
        assertTrue(engine.run(archive, dest, deleteEmptyZip = false) is LowSpaceRunResult.Completed)
        assertArrayEquals(payload, File(dest, pathname).readBytes())
        assertArrayEquals(ByteArray(1024), archive.readBytes())
    }

    @Test
    fun zip64SourceLeavesAValidEmptyZip() {
        val archive = tmp.newFile("empty-zip64-source.zip")
        writeNestedZip(archive, linkedMapOf("file.txt" to "sample".toByteArray()))
        val classic = archive.readBytes()
        val eocdAt = classic.size - 22
        val eocd = ByteBuffer.wrap(classic).order(ByteOrder.LITTLE_ENDIAN)
        val cdSize = eocd.getInt(eocdAt + 12).toLong()
        val cdOffset = eocd.getInt(eocdAt + 16).toLong()
        val extension = ByteBuffer.allocate(76).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x06064b50).putLong(44L).putShort(45).putShort(45)
            .putInt(0).putInt(0).putLong(1).putLong(1).putLong(cdSize).putLong(cdOffset)
            .putInt(0x07064b50).putInt(0).putLong(eocdAt.toLong()).putInt(1).array()
        archive.writeBytes(classic.copyOfRange(0, eocdAt) + extension + classic.copyOfRange(eocdAt, classic.size))
        val dest = tmp.newFolder("empty-zip64-out")
        val engine = makeEngine()
        assertTrue(engine.inspect(archive, dest).usesZip64)
        val result = engine.run(archive, dest, deleteEmptyZip = false)
        assertTrue("Expected complete, got $result", result is LowSpaceRunResult.Completed)
        assertEquals(22L, archive.length())
        ZipFile(archive).use { assertEquals(0, it.size()) }
        assertEquals("sample", File(dest, "file.txt").readText())
    }

    private data class RecoveryFixture(
        val engine: LowSpaceZipEngine,
        val journalDir: File,
        val archive: File,
        val destination: File,
        val intent: CutIntent,
        val archiveBefore: ByteArray,
        val output: File,
        val outputBefore: ByteArray
    ) {
        fun writeCut(partial: Boolean) {
            RandomAccessFile(archive, "rw").use { file ->
                file.seek(intent.boundary)
                file.write(intent.patch, 0, if (partial) intent.patch.size / 2 else intent.patch.size)
                if (!partial) file.setLength(intent.newSize)
                file.fd.sync()
            }
        }

        fun quarantine(): String {
            assertEquals(LowSpaceDiscardResult.Discarded, engine.quarantinePendingJob())
            return engine.listQuarantinedJobs(archive).single().id
        }
    }

    private fun makeRecoveryFixture(): RecoveryFixture {
        val outputBytes = "already verified member".repeat(16).toByteArray()
        val archive = tmp.newFile("checkpoint.zip")
        writeNestedZip(archive, linkedMapOf("a.txt" to "remaining member".toByteArray(), "folder/b.txt" to outputBytes))
        val before = archive.readBytes()
        val dest = tmp.newFolder("checkpoint-out")
        val output = File(dest, "folder/b.txt").apply { parentFile!!.mkdirs(); writeBytes(outputBytes) }
        val journalDir = tmp.newFolder("checkpoint-journal")
        val source = object : RandomAccessSource {
            override val length: Long get() = before.size.toLong()
            override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                before.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
            }
            override fun close() = Unit
        }
        val parsed = LowSpaceZipFormat.parse(source)
        val patch = parsed.buildTrailer(1)
        val boundary = parsed.physicalEntries[1].localOffset.toInt()
        val newSize = boundary + patch.size
        val oldPatch = before.copyOfRange(boundary, newSize)
        val sourceId = "${Files.getAttribute(archive.toPath(), "unix:dev")}:${Files.getAttribute(archive.toPath(), "unix:ino")}"
        val intent = CutIntent(
            archivePath = archive.canonicalPath,
            destDir = dest.canonicalPath,
            sourceId = sourceId,
            deleteEmptyZip = false,
            boundary = boundary.toLong(),
            oldSize = before.size.toLong(),
            newSize = newSize.toLong(),
            oldFileSha = sha256Hex(oldPatch),
            newFileSha = sha256Hex(patch),
            suffixSha = sha256Hex(before.copyOfRange(newSize, before.size)),
            remainingEntries = 1,
            filesDone = 1,
            filesTotal = 2,
            reclaimedBytes = (before.size - newSize).toLong(),
            patch = patch,
            oldPatch = oldPatch,
            outputs = listOf(CutOutput("folder/b.txt", false, outputBytes.size.toLong(), sha256Hex(outputBytes)))
        )
        LowSpaceZipJournal(journalDir).saveIntent(intent)
        return RecoveryFixture(LowSpaceZipEngine(journalDir), journalDir, archive, dest, intent, before, output, outputBytes)
    }

    @Test
    fun resumeRefusesToTruncateUntilRestoredOutputIsDurable() {
        val state = makeRecoveryFixture()
        state.writeCut(partial = true)
        // Another program restored the right bytes, not necessarily a persisted file.
        val archived = File(state.output.parentFile, "old-output")
        Files.move(state.output.toPath(), archived.toPath())
        state.output.writeBytes(state.outputBefore)
        val restoredIdentity = directNamedIdentity(state.output.canonicalFile)
        val job = checkNotNull(state.engine.loadPendingJob())
        var syncAttempts = 0
        state.engine.syncMatchedOutput = { pinned ->
            assertEquals(restoredIdentity.toString(), pinned.identity)
            assertTrue(pinned.verifyNamedSource())
            syncAttempts++
            throw java.io.IOException("destination writeback failed")
        }

        val failure = state.engine.resumePendingJob(expectedGeneration = job.journalGeneration)
        assertEquals(LowSpaceFailure.IO_ERROR, (failure as LowSpaceRunResult.Failed).failure)
        assertEquals(1, syncAttempts)
        assertEquals(state.intent.oldSize, state.archive.length())
        assertArrayEquals(state.outputBefore, state.output.readBytes())
        assertEquals(job.journalGeneration, state.engine.loadPendingJob()?.journalGeneration)

        val reopened = LowSpaceZipEngine(state.journalDir)
        val resumed = reopened.resumePendingJob(expectedGeneration = job.journalGeneration)
        assertTrue("Expected exact retry: $resumed", resumed is LowSpaceRunResult.Completed)
        assertEquals("remaining member", File(state.destination, "a.txt").readText())
        assertArrayEquals(state.outputBefore, state.output.readBytes())
    }

    @Test
    fun quarantineActivationIsReadOnlyAndExplicitResumeFinishesTheCut() {
        val state = makeRecoveryFixture()
        state.writeCut(partial = true)
        val partial = state.archive.readBytes()
        val id = state.quarantine()
        val engine = state.engine
        val rawBackup = File(state.journalDir, "$id/low-space-zip.state")
        val rawState = rawBackup.readBytes()
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
        assertTrue(engine.listQuarantinedJobs(File(state.destination, "unrelated.zip")).isEmpty())
        val wrong = engine.activateQuarantinedJob(id, state.archive, tmp.newFolder("wrong-destination"))
        assertEquals(LowSpaceFailure.JOB_PENDING, (wrong as LowSpaceRecoveryResult.Refused).failure)
        val badId = engine.activateQuarantinedJob("not-a-checkpoint", state.archive, state.destination)
        assertEquals(LowSpaceFailure.JOURNAL_CORRUPT, (badId as LowSpaceRecoveryResult.Refused).failure)

        val recovered = engine.activateQuarantinedJob(id, state.archive, state.destination)
        assertTrue("Expected activation, got $recovered", recovered is LowSpaceRecoveryResult.Activated)
        assertArrayEquals(partial, state.archive.readBytes())
        assertArrayEquals(state.outputBefore, state.output.readBytes())
        assertArrayEquals(rawState, rawBackup.readBytes())
        val second = engine.activateQuarantinedJob(id, state.archive, state.destination)
        assertEquals(LowSpaceFailure.JOB_PENDING, (second as LowSpaceRecoveryResult.Refused).failure)
        assertArrayEquals(partial, state.archive.readBytes())
        val finished = engine.resumePendingJob(expectedArchive = state.archive, expectedDestination = state.destination)
        assertTrue("Expected completed after explicit resume: $finished", finished is LowSpaceRunResult.Completed)
        assertEquals("remaining member", File(state.destination, "a.txt").readText())
        assertArrayEquals(rawState, rawBackup.readBytes())
    }

    @Test
    fun quarantineActivationRefusesChangedSuffixAndMissingOutput() {
        val state = makeRecoveryFixture()
        val id = state.quarantine()
        assertTrue(state.output.delete())
        val failedOutput = state.engine.activateQuarantinedJob(id, state.archive, state.destination)
        assertEquals(LowSpaceFailure.VERIFY_FAILED, (failedOutput as LowSpaceRecoveryResult.Refused).failure)
        assertArrayEquals(state.archiveBefore, state.archive.readBytes())
        state.output.writeBytes(state.outputBefore)
        val altered = state.archiveBefore.copyOf().apply {
            val index = state.intent.newSize.toInt()
            this[index] = (this[index].toInt() xor 1).toByte()
        }
        state.archive.writeBytes(altered) // Deliberately changes bytes, not inode or length.
        val failedSource = state.engine.activateQuarantinedJob(id, state.archive, state.destination)
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (failedSource as LowSpaceRecoveryResult.Refused).failure)
        assertArrayEquals(altered, state.archive.readBytes())
        assertEquals(LowSpacePendingStatus.None, state.engine.pendingJobStatus())
        assertEquals(id, state.engine.listQuarantinedJobs(state.archive).single().id)
    }

    @Test
    fun activatesAlreadyTruncatedIntactRemainderWithoutWritingIt() {
        val state = makeRecoveryFixture()
        state.writeCut(partial = false)
        val shrunk = state.archive.readBytes()
        val id = state.quarantine()
        val result = state.engine.activateQuarantinedJob(id, state.archive, state.destination)
        assertTrue("Expected activation for a completed cut, got $result", result is LowSpaceRecoveryResult.Activated)
        assertArrayEquals(shrunk, state.archive.readBytes())
        val rollback = state.engine.rollbackPendingCut(state.archive, state.destination)
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (rollback as LowSpaceRecoveryResult.Refused).failure)
        assertArrayEquals(shrunk, state.archive.readBytes())
        ZipFile(state.archive).use { assertEquals(1, it.size()) }
    }

    @Test
    fun rollsBackPartialTrailerWithoutDependingOnOutputAndNeverTruncates() {
        val state = makeRecoveryFixture()
        state.writeCut(partial = true)
        state.output.writeText("user has replaced the output")
        val untouchedOutput = state.output.readBytes()
        assertEquals(LowSpaceRecoveryResult.RolledBack, state.engine.rollbackPendingCut(state.archive, state.destination))
        assertArrayEquals(state.archiveBefore, state.archive.readBytes())
        assertArrayEquals(untouchedOutput, state.output.readBytes())
        assertEquals(LowSpacePendingStatus.None, state.engine.pendingJobStatus())
        ZipFile(state.archive).use { assertEquals(2, it.size()) }
    }

    @Test
    fun staleRollbackConfirmationCannotActOnReactivatedIdenticalJournal() {
        val state = makeRecoveryFixture()
        state.writeCut(partial = true)
        val partial = state.archive.readBytes()
        val originalJob = state.engine.loadPendingJob()!!
        val originalGeneration = requireNotNull(originalJob.journalGeneration)
        val id = state.quarantine()
        assertEquals(originalJob, state.engine.listQuarantinedJobs(state.archive).single().job)

        val activated = state.engine.activateQuarantinedJob(id, state.archive, state.destination)
            as LowSpaceRecoveryResult.Activated
        val newJob = state.engine.loadPendingJob()!!
        val newGeneration = requireNotNull(newJob.journalGeneration)
        assertEquals(newJob, activated.job)
        assertEquals(originalJob.copy(journalGeneration = null), newJob.copy(journalGeneration = null))
        assertNotEquals(originalGeneration, newGeneration)

        val stale = state.engine.rollbackPendingCut(state.archive, state.destination, originalGeneration)
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (stale as LowSpaceRecoveryResult.Refused).failure)
        assertArrayEquals(partial, state.archive.readBytes())
        assertArrayEquals(state.outputBefore, state.output.readBytes())
        assertEquals(newJob, state.engine.loadPendingJob())

        assertEquals(
            LowSpaceRecoveryResult.RolledBack,
            state.engine.rollbackPendingCut(state.archive, state.destination, newGeneration)
        )
        assertArrayEquals(state.archiveBefore, state.archive.readBytes())
        assertEquals(LowSpacePendingStatus.None, state.engine.pendingJobStatus())
    }

    @Test
    fun staleResumeConfirmationCannotShrinkReactivatedJournal() {
        val state = makeRecoveryFixture()
        state.writeCut(partial = true)
        val partial = state.archive.readBytes()
        val oldGeneration = requireNotNull(state.engine.loadPendingJob()!!.journalGeneration)
        val id = state.quarantine()
        val restored = state.engine.activateQuarantinedJob(id, state.archive, state.destination)
            as LowSpaceRecoveryResult.Activated
        val newGeneration = requireNotNull(restored.job.journalGeneration)
        assertNotEquals(oldGeneration, newGeneration)
        val oldResume = state.engine.resumePendingJob(
            expectedArchive = state.archive,
            expectedDestination = state.destination,
            expectedGeneration = oldGeneration
        ) as LowSpaceRunResult.Failed
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, oldResume.failure)
        assertArrayEquals(partial, state.archive.readBytes())
        assertArrayEquals(state.outputBefore, state.output.readBytes())
        assertEquals(restored.job, state.engine.loadPendingJob())
        val resumed = state.engine.resumePendingJob(
            expectedArchive = state.archive,
            expectedDestination = state.destination,
            expectedGeneration = newGeneration
        )
        assertTrue("Current generation must resume: $resumed", resumed is LowSpaceRunResult.Completed)
        assertEquals("remaining member", File(state.destination, "a.txt").readText())
    }

    @Test
    fun ordinaryExtractAndAutoCleanupRespectPendingJournalAndPathAliases() {
        val state = makeRecoveryFixture()
        val unrelated = tmp.newFile("unrelated.zip")
        val alias = File(state.archive.parentFile, "checkpoint-alias.zip")
        Files.createSymbolicLink(alias.toPath(), state.archive.toPath())
        assertFalse(ordinaryArchiveMayExtract(state.archive, state.journalDir))
        assertFalse(ordinaryArchiveMayExtract(alias, state.journalDir))
        assertTrue(ordinaryArchiveMayExtract(unrelated, state.journalDir))
        assertFalse(extractedOriginalsMayBeDeleted(listOf(unrelated, alias), state.journalDir))
        assertTrue(extractedOriginalsMayBeDeleted(listOf(unrelated), state.journalDir))

        // A broken private header cannot identify the protected source or
        // destination, so even ordinary publication waits for quarantine.
        val journal = File(state.journalDir, "low-space-zip.state")
        journal.writeText("corrupted")
        assertTrue(state.engine.pendingJobStatus() is LowSpacePendingStatus.Unreadable)
        assertFalse(ordinaryArchiveMayExtract(unrelated, state.journalDir))
        assertFalse(extractedOriginalsMayBeDeleted(listOf(unrelated), state.journalDir))
        assertArrayEquals(state.archiveBefore, state.archive.readBytes())
        assertEquals(LowSpaceDiscardResult.Discarded, state.engine.quarantinePendingJob())
        assertTrue(ordinaryArchiveMayExtract(unrelated, state.journalDir))
        assertTrue(extractedOriginalsMayBeDeleted(listOf(unrelated), state.journalDir))
    }

    @Test
    fun ordinaryAdmissionFailsClosedWhileRecoveryOwnsEngineLock() {
        val state = makeRecoveryFixture()
        val unrelated = tmp.newFile("unrelated.zip")
        var checked = false
        val result = state.engine.resumePendingJob(
            expectedArchive = state.archive,
            expectedDestination = state.destination,
            onProgress = {
                if (it.phase == LowSpacePhase.RECOVERING) {
                    assertFalse(ordinaryArchiveMayExtract(unrelated, state.journalDir))
                    assertFalse(extractedOriginalsMayBeDeleted(listOf(unrelated), state.journalDir))
                    checked = true
                }
            },
            isCancelled = { true }
        )
        assertTrue(checked)
        assertTrue(result is LowSpaceRunResult.Paused)
        assertArrayEquals(state.archiveBefore, state.archive.readBytes())
    }

    @Test
    fun rollbackConfirmationAlsoWorksWithLegacyJournalWithoutSaveNonce() {
        val state = makeRecoveryFixture()
        val stateFile = File(state.journalDir, "low-space-zip.state")
        val serialized = stateFile.readBytes()
        val props = java.util.Properties().apply {
            load(java.io.ByteArrayInputStream(serialized, 65, serialized.size - 65))
            setProperty("version", getProperty("cutVersion"))
            remove("cutVersion")
            remove("outputBytesExact")
            remove("intentNonce")
        }
        val legacyBody = java.io.ByteArrayOutputStream().apply { props.store(this, "legacy journal") }.toByteArray()
        val legacyGeneration = sha256Hex(legacyBody)
        stateFile.writeBytes("$legacyGeneration\n".toByteArray(Charsets.US_ASCII) + legacyBody)
        state.writeCut(partial = true)
        assertEquals(legacyGeneration, state.engine.loadPendingJob()!!.journalGeneration)
        assertEquals(
            LowSpaceRecoveryResult.RolledBack,
            state.engine.rollbackPendingCut(state.archive, state.destination, legacyGeneration)
        )
        assertArrayEquals(state.archiveBefore, state.archive.readBytes())
    }

    @Test
    fun quarantineRefusesReplacementInodeEvenWhenBytesMatch() {
        val state = makeRecoveryFixture()
        val id = state.quarantine()
        val replacement = tmp.newFile("replacement.zip").apply { writeBytes(state.archiveBefore) }
        Files.move(replacement.toPath(), state.archive.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        val result = state.engine.activateQuarantinedJob(id, state.archive, state.destination)
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (result as LowSpaceRecoveryResult.Refused).failure)
        assertArrayEquals(state.archiveBefore, state.archive.readBytes())
        assertEquals(LowSpacePendingStatus.None, state.engine.pendingJobStatus())
    }

    private class MemoryArchiveAccess(
        override val archive: File,
        start: ByteArray,
        override val device: Long,
        actor: String = "shizuku:2000",
        override val writable: Boolean = true
    ) : LowSpaceArchiveAccess {
        override val inode: Long = 99L
        override val identity = "$actor:$device:$inode"
        var bytes = start.copyOf()
            private set
        var nameStillMatches = true
        var writes = 0
            private set
        var closes = 0
            private set
        override val length get() = bytes.size.toLong()

        override fun verifyNamedSource() = nameStillMatches

        var readAction: (Long, Int) -> Unit = { _, _ -> }
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
            readAction(offset, count)
        }

        override fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int) {
            check(writable)
            writes++
            buffer.copyInto(bytes, offset.toInt(), srcOffset, srcOffset + count)
        }

        override fun truncate(newLength: Long) {
            check(writable)
            writes++
            bytes = bytes.copyOf(newLength.toInt())
        }

        var syncAction: () -> Unit = {}
        override fun sync() = syncAction()
        override fun close() { closes++ }
    }

    private fun testDevice(path: File): Long = (Files.getAttribute(path.toPath(), "unix:dev") as Number).toLong()

    @Test
    fun extractsFromASelectionWithNoAppAccessiblePathAndKeepsTheBorrowedRemainder() {
        val fixture = tmp.newFile("fd-fixture.zip")
        val data = "data read only from the authorized handle".toByteArray()
        writeNestedZip(fixture, linkedMapOf("nested/file.txt" to data))
        val destination = tmp.newFolder("fd-out")
        val inaccessibleName = File(tmp.root, "no-app-access/selected.zip")
        val access = MemoryArchiveAccess(inaccessibleName, fixture.readBytes(), testDevice(destination))
        val engine = LowSpaceZipEngine(tmp.newFolder("fd-journal"), archiveAccess = access)
        assertFalse(inaccessibleName.exists())
        assertTrue(engine.inspect(inaccessibleName, destination).eligible)
        val result = engine.run(inaccessibleName, destination, deleteEmptyZip = true)
        assertTrue("Expected completion via the pinned handle, got $result", result is LowSpaceRunResult.Completed)
        assertFalse((result as LowSpaceRunResult.Completed).deletedEmptyZip)
        assertFalse(inaccessibleName.exists())
        assertEquals(0, access.closes)
        assertTrue(access.writes > 0)
        assertArrayEquals(data, File(destination, "nested/file.txt").readBytes())
        val residual = tmp.newFile("fd-empty-remainder.zip").apply { writeBytes(access.bytes) }
        ZipFile(residual).use { assertEquals(0, it.size()) }
    }

    @Test
    fun changedDescriptorNameStopsTheCutWithoutAnySourceWrite() {
        val fixture = tmp.newFile("fd-name-check.zip")
        writeNestedZip(fixture, linkedMapOf("note.txt" to "contents".toByteArray()))
        val before = fixture.readBytes()
        val destination = tmp.newFolder("fd-name-out")
        val boundName = File(tmp.root, "private/name-check.zip")
        val access = MemoryArchiveAccess(boundName, before, testDevice(destination))
        val engine = LowSpaceZipEngine(tmp.newFolder("fd-name-journal"), archiveAccess = access)
        val result = engine.run(boundName, destination, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) access.nameStillMatches = false
        })
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (result as LowSpaceRunResult.Failed).failure)
        assertEquals(0, access.writes)
        assertArrayEquals(before, access.bytes)
    }

    @Test
    fun readonlyOrCrossVolumePinnedSourceNeverCreatesOutput() {
        val fixture = tmp.newFile("fd-readonly.zip")
        writeNestedZip(fixture, linkedMapOf("note.txt" to "contents".toByteArray()))
        val before = fixture.readBytes()
        val boundName = File(tmp.root, "private/readonly.zip")
        val readOnly = MemoryArchiveAccess(boundName, before, testDevice(tmp.root), writable = false)
        val readEngine = LowSpaceZipEngine(tmp.newFolder("fd-ro-journal"), archiveAccess = readOnly)
        val out = File(tmp.root, "fd-ro-no-output")
        assertTrue(readEngine.inspect(boundName, out).eligible)
        assertEquals(LowSpaceFailure.IO_ERROR, (readEngine.run(boundName, out) as LowSpaceRunResult.Failed).failure)
        assertFalse(out.exists())
        val wrongDevice = MemoryArchiveAccess(boundName, before, testDevice(tmp.root) + 1L)
        val wrongEngine = LowSpaceZipEngine(tmp.newFolder("fd-other-journal"), archiveAccess = wrongDevice)
        assertEquals(LowSpaceFailure.DIFFERENT_VOLUME, (wrongEngine.run(boundName, out) as LowSpaceRunResult.Failed).failure)
        assertFalse(out.exists())
    }

    @Test
    fun restoresOnlyTheRecordedPinnedActorAndLeavesAnEmptyRemainder() {
        val state = makeRecoveryFixture()
        val intentFile = LowSpaceZipJournal(state.journalDir)
        intentFile.clear()
        val pinnedName = File(tmp.root, "other-actor/protected.zip")
        val access = MemoryArchiveAccess(pinnedName, state.archiveBefore, testDevice(state.destination))
        val pinnedIntent = state.intent.copy(archivePath = pinnedName.path, sourceId = access.identity)
        intentFile.saveIntent(pinnedIntent)
        assertEquals(access.identity, state.engine.loadPendingJob()!!.sourceIdentity)
        val differentActor = MemoryArchiveAccess(pinnedName, state.archiveBefore, access.device, actor = "shizuku:0")
        val wrong = LowSpaceZipEngine(state.journalDir, archiveAccess = differentActor)
        val refused = wrong.resumePendingJob(expectedArchive = pinnedName, expectedDestination = state.destination)
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (refused as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(state.archiveBefore, differentActor.bytes)
        assertEquals(0, differentActor.writes)

        val correct = LowSpaceZipEngine(state.journalDir, archiveAccess = access)
        val recovered = correct.resumePendingJob(expectedArchive = pinnedName, expectedDestination = state.destination)
        assertTrue("Expected authorized resume, got $recovered", recovered is LowSpaceRunResult.Completed)
        assertFalse((recovered as LowSpaceRunResult.Completed).deletedEmptyZip)
        assertArrayEquals(state.outputBefore, state.output.readBytes())
        assertEquals("remaining member", File(state.destination, "a.txt").readText())
        assertEquals(22, access.bytes.size)
    }

    @Test
    fun detectsConflictingFirstMemberBeforeShrinkingAnyLaterBatch() {
        val entries = linkedMapOf<String, ByteArray?>("first.txt" to "first".toByteArray())
        repeat(75) { entries["other-$it"] = byteArrayOf(1) }
        val zip = tmp.newFile("conflict.zip")
        val tar = tmp.newFile("conflict.tar")
        writeNestedZip(zip, entries)
        writeTar(tar, entries.map { it.key to checkNotNull(it.value) })
        for (archive in listOf(zip, tar)) {
            val before = archive.readBytes()
            val dest = tmp.newFolder()
            File(dest, "first.txt").writeText("wrong")
            val result = makeEngine().run(archive, dest) as LowSpaceRunResult.Failed
            assertEquals(LowSpaceFailure.OVERWRITE_CONFLICT, result.failure)
            assertArrayEquals(before, archive.readBytes())
            assertEquals(listOf("first.txt"), dest.list()!!.toList())
        }
    }

    @Test
    fun rejectsMemberThatWouldReplaceItsParentDirectory() {
        val source = tmp.newFile("parent.zip")
        writeNestedZip(source, linkedMapOf("a/b" to byteArrayOf(1), "a" to byteArrayOf(2)))
        val dest = tmp.newFolder()
        val before = source.readBytes()
        assertTrue(makeEngine().run(source, dest) is LowSpaceRunResult.Failed)
        assertArrayEquals(before, source.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
    }

    @Test
    fun failedNextBatchReportsThePreviousDurableCut() {
        val entries = linkedMapOf<String, ByteArray?>()
        repeat(MoltBatchWindow.MAX_FILES + 1) { entries["f$it"] = byteArrayOf(it.toByte()) }
        for (format in listOf("zip", "tar")) {
            val source = tmp.newFile("batch-progress.$format")
            if (format == "zip") writeNestedZip(source, entries)
            else writeTar(source, entries.map { it.key to checkNotNull(it.value) })
            val originalSize = source.length()
            val out = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder(), renameNoReplace = { _, dst ->
                if (dst.name == "f0") 3 else 2
            })
            val events = ArrayList<LowSpaceProgress>()
            val result = engine.run(source, out, onProgress = { events.add(it) })
            assertEquals(LowSpaceFailure.IO_ERROR, (result as LowSpaceRunResult.Failed).failure)
            val last = events.last()
            assertEquals(LowSpacePhase.FAILED, last.phase)
            assertEquals(entries.size - 1, last.filesDone)
            assertEquals(entries.size, last.filesTotal)
            assertEquals((entries.size - 1).toLong(), last.bytesDone)
            assertEquals(entries.size.toLong(), last.bytesTotal)
            assertTrue(source.length() < originalSize)
            assertEquals(originalSize - source.length(), last.reclaimedBytes)
            assertFalse(File(out, "f0").exists())
        }
    }

    @Test
    fun refusesSameLengthChangesAfterDecodingAcrossTheWholeDiscardedRange() {
        // Mutation before journal creation, once in the overwritten trailer window and
        // once in the suffix. Use stored data so the byte offsets are deterministic.
        val payload = ByteArray(2048) { 0x31 }
        for (format in listOf("zip", "tar")) {
            for (inTrailer in listOf(true, false)) {
                val archive = tmp.newFile()
                if (format == "zip") writeNestedZip(archive, linkedMapOf("one" to payload))
                else writeTar(archive, listOf("one" to payload))
                val offset = when {
                    format == "tar" && inTrailer -> 513
                    format == "tar" -> 1200
                    inTrailer -> 1 // ZIP local header, part of the 22-byte final trailer.
                    else -> 100
                }
                val original = archive.readBytes()
                val changed = original.copyOf().apply { this[offset] = (this[offset].toInt() xor 1).toByte() }
                val dest = tmp.newFolder()
                val engine = LowSpaceZipEngine(tmp.newFolder(), renameNoReplace = { _, _ ->
                    RandomAccessFile(archive, "rw").use { f -> f.seek(offset.toLong()); f.write(changed[offset].toInt()) }
                    2
                })
                val result = engine.run(archive, dest, deleteEmptyZip = false)
                assertTrue("$format $inTrailer: $result", result is LowSpaceRunResult.Failed)
                assertEquals(LowSpaceFailure.SOURCE_CHANGED, (result as LowSpaceRunResult.Failed).failure)
                assertArrayEquals(changed, archive.readBytes())
                assertArrayEquals(payload, File(dest, "one").readBytes())
                assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
            }
        }
    }

    @Test
    fun canPauseDuringTheInitialDiscardedRangeScanWithoutStaging() {
        val fixture = tmp.newFile("cancel-in-snapshot.zip")
        val payload = ByteArray(1024 * 1024 + 17) { 0x31 }
        writeNestedZip(fixture, linkedMapOf("one" to payload))
        val before = fixture.readBytes()
        val dest = tmp.newFolder()
        val selected = File(tmp.root, "pinned/cancel-in-snapshot.zip")
        val access = MemoryArchiveAccess(selected, before, testDevice(dest))
        var cancelled = false
        var readsAfterCancel = 0
        access.readAction = { offset, count ->
            if (cancelled) readsAfterCancel++
            // First full buffer of the pre-staging hash following the expected
            // 22-byte empty ZIP trailer, not the member's actual data offset.
            if (offset == 22L && count == 256 * 1024) cancelled = true
        }
        val engine = LowSpaceZipEngine(tmp.newFolder(), archiveAccess = access)
        val result = engine.run(selected, dest, isCancelled = { cancelled })
        assertTrue("Expected cancellation during source scan, got $result", result is LowSpaceRunResult.Paused)
        assertTrue(cancelled)
        assertEquals(0, readsAfterCancel)
        assertEquals(0, (result as LowSpaceRunResult.Paused).filesDone)
        assertEquals(1, result.filesTotal)
        assertEquals(0L, result.bytesReclaimed)
        assertEquals(0, access.writes)
        assertTrue(dest.listFiles()!!.isEmpty())
        assertArrayEquals(before, access.bytes)
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
    }

    private fun legacySolidReplayFixture(): ByteArray {
        return java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(
            java.util.Base64.getDecoder().decode(
            "H4sIAAAAAAACA+3bTSvEURQH4DsSg8hSoiiNlTHTlJJGIza24wNoiIy3xX9GyktmZaX4DpYSX0BNkvVs+Qh2tiLMkB2y1XPqdn" +
            "5179Opuz/5QjTY2xomaqV46AwfVdzaCdWh0Pce6ycMH90W670/1dy4z0/l56JCVBpNJdOZZKZ9oxCtLUUjpcWVpY1CNt1eWS1X" +
            "K4mQGas/7o6Fjrbt44bPtISB976cSi4UN7tPqp/z9l/OyuOn8cPX8HM1nc/GPlI1zN8/PF715J77935BXbWZr3zwdL1+OX16Uf" +
            "mZxO4RBEEQBEEQBEEQBEEQBEEQBEEQBEEQBEEQBEEQBEEQBEEQBEEQBEGQv5C7+GS5VkmE1LeLZen6Ypl/RRAEQRAEQRAEQRAE" +
            "QRAEQRAEQRAEQRAEQRAEQRAEQRAEQRAEQRAE+Rfk7ia7G3Kt4Q2lf4pvCm0AAA=="
            )
        )).use { it.readBytes() }
    }

    @Test
    fun solidRarReplayRetainsProofOfHistoryBeforeAndAfterJournaling() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        // rars 0.13.3 solid RAR5, two 17 MiB zero files. The oversized outputs
        // force two physical batches while keeping the fixture compact. The
        // test explicitly enables this expansion; production ratio defaults stay.
        val rar5 = (
            "526172211a070100dcde5e35030100044abab3581103061c041c00278cc66900000452415253726172732f302e31332e330a" +
            "6d61726b65722d736368656d613d310a8b3c5d5b180202f205048080c008200b09778f802b000666302e62696e80f52f0233" +
            "fd1efed7723d4870fdaff0000000000000000000000000000000000000000000000000000000000000000ffe8081f22901ff" +
            "1ffec520efff80000000000000000000000000000000000000000000000000000000000000000081f22901ff1ffec520efff" +
            "80000000000000000000000000000000000000000000000000000000000000000081f22901ff1ffec520efff800000000000" +
            "00000000000000000000000000000000000000000000000000000081f22901ff1ffec520efff800000000000000000000000" +
            "00000000000000000000000000000000000000000081f22901ff1ffec520efff800000000000000000000000000000000000" +
            "00000000000000000000000000000081f22901ff1ffec520efff800000000000000000000000000000000000000000000000" +
            "00000000000000000081f22901ff1ffec520efff800000000000000000000000000000000000000000000000000000000000" +
            "00000081f22901ff1ffec520efff80000000000000000000000000000000000000000000000000000000000000000081f229" +
            "01ff1ffec520efff80000000000000000000000000000000000000000000000000000000000000000081f22901ff1ffec520" +
            "efff80000000000000000000000000000000000000000000000000000000000000000081f22901ff1ffec520efff80000000" +
            "000000000000000000000000000000000000000000000000000000000081f22901ff1ffec520efff80000000000000000000" +
            "000000000000000000000000000000000000000000000081f22901ff1ffec520efff80000000000000000000000000000000" +
            "000000000000000000000000000000000081f22901ff1ffec520efff80000000000000000000000000000000000000000000" +
            "000000000000000000000081f22901ff1ffec520efff80000000000000000000000000000000000000000000000000000000" +
            "0000000000c1b22901ff1ffec520efff8000000000000000000000000000000000000000000000000000000000000000005a" +
            "24c29a180202ec05048080c008200b09778fc02b000666312e62696e81f22901ff1ffec520efff8000000000000000000000" +
            "0000000000000000000000000000000000000000000081f22901ff1ffec520efff8000000000000000000000000000000000" +
            "0000000000000000000000000000000081f22901ff1ffec520efff8000000000000000000000000000000000000000000000" +
            "0000000000000000000081f22901ff1ffec520efff8000000000000000000000000000000000000000000000000000000000" +
            "0000000081f22901ff1ffec520efff80000000000000000000000000000000000000000000000000000000000000000081f2" +
            "2901ff1ffec520efff80000000000000000000000000000000000000000000000000000000000000000081f22901ff1ffec5" +
            "20efff80000000000000000000000000000000000000000000000000000000000000000081f22901ff1ffec520efff800000" +
            "00000000000000000000000000000000000000000000000000000000000081f22901ff1ffec520efff800000000000000000" +
            "00000000000000000000000000000000000000000000000081f22901ff1ffec520efff800000000000000000000000000000" +
            "00000000000000000000000000000000000081f22901ff1ffec520efff800000000000000000000000000000000000000000" +
            "00000000000000000000000081f22901ff1ffec520efff800000000000000000000000000000000000000000000000000000" +
            "00000000000081f22901ff1ffec520efff800000000000000000000000000000000000000000000000000000000000000000" +
            "81f22901ff1ffec520efff80000000000000000000000000000000000000000000000000000000000000000081f22901ff1f" +
            "fec520efff80000000000000000000000000000000000000000000000000000000000000000081f22901ff1ffec520efff80" +
            "0000000000000000000000000000000000000000000000000000000000000000c1b22901ff1ffec520efff80000000000000" +
            "000000000000000000000000000000000000000000000000000019b23a3503050000"
        ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        // rars Rar40 solid writer, the same two 17 MiB zero files. The
        // archive's repeated compressed tables are gzip-wrapped only to keep
        // the fixture source small, and reconstructed before testing.
        val rar4 = legacySolidReplayFixture()
        val relaxed = LowSpaceLimits(maxCompressionRatio = 100000.0)
        for (original in listOf(rar4, rar5)) for (afterJournal in listOf(false, true)) {
            val dest = tmp.newFolder()
            val journal = tmp.newFolder()
            val selected = File(tmp.root, "pinned/solid-$afterJournal.rar")
            val access = MemoryArchiveAccess(selected, original, testDevice(dest))
            val entries = LowSpaceRarFormat.parse(access, relaxed).entries
            assertEquals(listOf(-1, 1), entries.map { it.rarReplayIndex })
            val history = entries.first().dataOffset.toInt()
            val tail = entries.last().memberStartOffset.toInt()
            val engine = LowSpaceZipEngine(journal, relaxed, archiveAccess = access)
            var changed = false
            fun mutateHistory() {
                access.bytes[history] = (access.bytes[history].toInt() xor 1).toByte()
                changed = true
            }
            access.syncAction = {
                if (afterJournal && access.writes > 0 && !changed) mutateHistory()
            }
            val result = engine.run(selected, dest, false, onProgress = {
                if (!afterJournal && !changed && it.phase == LowSpacePhase.SHRINKING) mutateHistory()
            })
            assertTrue("Expected retained-history mutation", changed)
            assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
            assertEquals(LowSpaceFailure.SOURCE_CHANGED, (result as LowSpaceRunResult.Failed).failure)
            assertEquals(original.size.toLong(), access.length)
            assertEquals((17L * 1024 * 1024), File(dest, "f1.bin").length())
            assertFalse(File(dest, "f0.bin").exists())
            if (afterJournal) {
                // Trailer write was durable; the journal must still bind the
                // exact original retained prefix during recovery after failure.
                val saved = checkNotNull(LowSpaceZipJournal(journal).loadIntent())
                val headerSize = if (original === rar4) LowSpaceRarFormat.PREFIX_SIZE.toInt() else LowSpaceRar5.PREFIX_SIZE.toInt()
                val start = entries.first().memberStartOffset.toInt()
                val mainHash = sha256Hex(original.copyOf(headerSize))
                val chainHash = sha256Hex(original.copyOfRange(start, tail))
                assertEquals(start.toLong(), saved.historyStart)
                assertEquals(headerSize, saved.historyHeaderBytes)
                val projected = original.copyOf(tail) + if (original === rar4) LowSpaceRarFormat.endHeader else LowSpaceRar5.endHeader
                val layoutSha = checkNotNull(LowSpaceRarFormat.parse(MemoryArchiveAccess(selected, projected, access.device), relaxed).rarStructureSha)
                assertEquals(sha256Hex("RAR-history-v5:$headerSize:$start:$tail:$mainHash:$chainHash:$layoutSha".toByteArray(Charsets.US_ASCII)), saved.historySha)
                assertTrue(access.writes > 0)
                val writes = access.writes
                val recovery = engine.resumePendingJob(expectedArchive = selected, expectedDestination = dest)
                assertTrue(recovery.toString(), recovery is LowSpaceRunResult.Failed)
                assertEquals(LowSpaceFailure.SOURCE_CHANGED, (recovery as LowSpaceRunResult.Failed).failure)
                assertEquals(writes, access.writes)
                assertEquals(original.size.toLong(), access.length)
                // Compatibility: an already pending v4 full-prefix proof still
                // refuses the changed history rather than adopting v5 semantics.
                val oldJournal = LowSpaceZipJournal(journal)
                oldJournal.clear()
                oldJournal.saveIntent(saved.copy(historySha = sha256Hex(original.copyOf(tail)),
                    historyStart = 0L, historyHeaderBytes = 0))
                val oldRecovery = engine.resumePendingJob(expectedArchive = selected, expectedDestination = dest)
                assertTrue(oldRecovery.toString(), oldRecovery is LowSpaceRunResult.Failed)
                assertEquals(LowSpaceFailure.SOURCE_CHANGED, (oldRecovery as LowSpaceRunResult.Failed).failure)
                assertEquals(writes, access.writes)
            } else {
                assertFalse(LowSpaceZipJournal(journal).hasPending())
                assertEquals(0, access.writes)
                assertArrayEquals(original.copyOf().apply { this[history] = (this[history].toInt() xor 1).toByte() }, access.bytes)
            }
        }
        for (original in listOf(rar4, rar5)) {
            val dest = tmp.newFolder()
            val selected = File(tmp.root, "pinned/solid-resume.rar")
            val access = MemoryArchiveAccess(selected, original, testDevice(dest))
            val engine = LowSpaceZipEngine(tmp.newFolder(), relaxed, archiveAccess = access)
            var pause = false
            val first = engine.run(selected, dest, false, onProgress = {
                if (it.phase == LowSpacePhase.SHRINKING) pause = true
            }, isCancelled = { pause })
            assertTrue(first.toString(), first is LowSpaceRunResult.Paused)
            assertEquals(1, engine.inspect(selected, dest).fileCount)
            assertTrue(access.length < original.size)
            val expected = ByteArray(17 * 1024 * 1024)
            assertArrayEquals(expected, File(dest, "f1.bin").readBytes())
            assertFalse(File(dest, "f0.bin").exists())
            val resumed = engine.resumePendingJob(expectedArchive = selected, expectedDestination = dest)
            assertTrue(resumed.toString(), resumed is LowSpaceRunResult.Completed)
            assertArrayEquals(expected, File(dest, "f0.bin").readBytes())
            val prefix = if (original === rar4) LowSpaceRarFormat.PREFIX_SIZE else LowSpaceRar5.PREFIX_SIZE
            val trailer = if (original === rar4) LowSpaceRarFormat.endHeader else LowSpaceRar5.endHeader
            assertArrayEquals(original.copyOf(prefix.toInt()) + trailer, access.bytes)
        }

    }

    @Test
    fun solidRarReplaysPastHugeUnrelatedSparseMemberAndRecoversRangeEvidence() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val fixture = legacySolidReplayFixture()
        val fixtureAccess = MemoryArchiveAccess(File(tmp.root, "fixture.rar"), fixture, 1)
        val limits = LowSpaceLimits(maxCompressionRatio = 100000.0)
        val fixtureEntries = LowSpaceRarFormat.parse(fixtureAccess, limits).entries
        // A legitimate independent STORE record with a sparse zero payload.
        // This deliberately moves the later solid chain beyond 256 MiB.
        val skipSize = LowSpaceRarFormat.MAX_REPLAY_BYTES + 4096
        val zeroBlock = ByteArray(64 * 1024)
        val crc = CRC32()
        var remaining = skipSize
        while (remaining > 0) {
            val n = minOf(remaining, zeroBlock.size.toLong()).toInt()
            crc.update(zeroBlock, 0, n)
            remaining -= n
        }
        val name = "untouched.bin".toByteArray()
        val header = ByteBuffer.allocate(32 + name.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0); put(0x74); putShort(0x8000.toShort()); putShort(capacity().toShort())
            putInt(skipSize.toInt()); putInt(skipSize.toInt()); put(2)
            putInt(crc.value.toInt()); putInt(0); put(29); put(0x30); putShort(name.size.toShort()); putInt(32); put(name)
        }.array()
        val headerCrc = CRC32().apply { update(header, 2, header.size - 2) }.value
        header[0] = headerCrc.toByte()
        header[1] = (headerCrc ushr 8).toByte()
        val prefixCount = fixtureEntries.first().memberStartOffset.toInt()
        val skippedStart = prefixCount.toLong() + header.size
        val chainStart = skippedStart + skipSize
        val dependentHeader = chainStart + fixtureEntries.last().memberStartOffset - prefixCount
        val historyAt = chainStart + fixtureEntries.first().dataOffset - prefixCount

        for (scenario in 0..2) {
            val afterJournal = scenario == 1
            val mutateLayout = scenario == 2
            val selected = tmp.newFile("big-solid-$scenario.rar")
            val dest = tmp.newFolder()
            val journalDir = tmp.newFolder()
            RandomAccessFile(selected, "rw").use { raf ->
                raf.write(fixture, 0, prefixCount)
                raf.write(header)
                raf.seek(chainStart) // Hole: no 256 MiB test allocation or staging.
                raf.write(fixture, prefixCount, fixture.size - prefixCount)
            }
            val originalLength = selected.length()
            RandomAccessFile(selected, "rw").use { raf ->
                var changed = false
                var writes = 0
                fun mutateHistory() {
                    if (mutateLayout) {
                        val edited = header.copyOf()
                        edited[20] = (edited[20].toInt() xor 1).toByte() // Valid new timestamp.
                        val crc = CRC32().apply { update(edited, 2, edited.size - 2) }.value
                        edited[0] = crc.toByte()
                        edited[1] = (crc ushr 8).toByte()
                        raf.seek(prefixCount.toLong())
                        raf.write(edited)
                    } else {
                        raf.seek(historyAt)
                        val byte = raf.readUnsignedByte()
                        raf.seek(historyAt)
                        raf.write(byte xor 1)
                    }
                    raf.fd.sync()
                    changed = true
                }
                val access = object : LowSpaceArchiveAccess {
                    override val archive = selected
                    override val device = testDevice(selected)
                    override val inode = (Files.getAttribute(selected.toPath(), "unix:ino") as Number).toLong()
                    override val identity = "shizuku:2000:$device:$inode"
                    override val length get() = raf.length()
                    override fun verifyNamedSource() = selected.exists() &&
                        (Files.getAttribute(selected.toPath(), "unix:ino") as Number).toLong() == inode
                    override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                        assertTrue("Read unrelated 256 MiB stored payload at $offset",
                            (offset == 0L && count <= 512) || offset + count <= skippedStart || offset >= chainStart)
                        raf.seek(offset)
                        raf.readFully(buffer, dstOffset, count)
                    }
                    override fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int) {
                        writes++; raf.seek(offset); raf.write(buffer, srcOffset, count)
                    }
                    override fun truncate(newLength: Long) { writes++; raf.setLength(newLength) }
                    override fun sync() {
                        raf.fd.sync()
                        if (afterJournal && writes > 0 && !changed) mutateHistory()
                    }
                    override fun close() = Unit
                }
                val engine = LowSpaceZipEngine(journalDir, limits, archiveAccess = access)
                val plan = engine.inspect(selected, dest)
                assertTrue(plan.toString(), plan.eligible)
                assertEquals(3, plan.fileCount)
                val result = engine.run(selected, dest, false, onProgress = {
                    if (!afterJournal && !changed && it.phase == LowSpacePhase.SHRINKING) mutateHistory()
                })
                assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
                assertEquals(LowSpaceFailure.SOURCE_CHANGED, (result as LowSpaceRunResult.Failed).failure)
                assertTrue(changed)
                assertEquals(originalLength, access.length)
                assertFalse(File(dest, "untouched.bin").exists())
                assertEquals(17L * 1024 * 1024, File(dest, "f1.bin").length())
                if (afterJournal) {
                    val saved = checkNotNull(LowSpaceZipJournal(journalDir).loadIntent())
                    assertEquals(chainStart, saved.historyStart)
                    assertEquals(dependentHeader, saved.boundary)
                    assertEquals(LowSpaceRarFormat.PREFIX_SIZE.toInt(), saved.historyHeaderBytes)
                    assertTrue(saved.historyStart > LowSpaceRarFormat.MAX_REPLAY_BYTES)
                    val before = writes
                    val refused = engine.resumePendingJob(expectedArchive = selected, expectedDestination = dest)
                    assertTrue(refused.toString(), refused is LowSpaceRunResult.Failed)
                    assertEquals(LowSpaceFailure.SOURCE_CHANGED, (refused as LowSpaceRunResult.Failed).failure)
                    assertEquals(before, writes)
                    assertEquals(originalLength, access.length)
                } else {
                    assertEquals(0, writes)
                    assertFalse(LowSpaceZipJournal(journalDir).hasPending())
                    if (!mutateLayout) {
                    // Restore the externally mutated byte, finish two actual
                    // cuts and pause before extracting the huge unrelated file.
                    raf.seek(historyAt)
                    raf.write(fixture[fixtureEntries.first().dataOffset.toInt()].toInt() and 255)
                    repeat(2) { index ->
                        var pause = false
                        val progress: (LowSpaceProgress) -> Unit = {
                            if (it.phase == LowSpacePhase.SHRINKING) pause = true
                        }
                        val partial = if (index == 0) {
                            engine.run(selected, dest, false, onProgress = progress, isCancelled = { pause })
                        } else {
                            engine.resumePendingJob(expectedArchive = selected, expectedDestination = dest,
                                onProgress = progress, isCancelled = { pause })
                        }
                        assertTrue(partial.toString(), partial is LowSpaceRunResult.Paused)
                    }
                    assertEquals(1, engine.inspect(selected, dest).fileCount)
                    assertEquals(chainStart + LowSpaceRarFormat.endHeader.size, access.length)
                    assertEquals(17L * 1024 * 1024, File(dest, "f0.bin").length())
                    assertFalse(File(dest, "untouched.bin").exists())
                    }
                }
            }
        }
    }

    @Test
    fun doesNotReuseASevenZSolidPlaintextCacheAcrossTheSourceSnapshot() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        // Three-file solid LZMA2 fixture used by LowSpaceSevenZTest.
        val before = ("377abcaf271c0004462a326622000000000000005000000000000000b67d0fdae0044b001a5d00379b88e68dcc114a55" +
            "f2fd56c25f628500097b4dea85aa463c00000104060001092200070b010001212101000c844c00080d0309812c812c0a" +
            "01e79047975fd19adcb1c8039b00000503111d006f006e0065000000740077006f000000740068007200650065000000" +
            "0000").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val dest = tmp.newFolder()
        val alreadyThere = File(dest, "one").apply { writeText("one".repeat(100)) }
        val selected = File(tmp.root, "pinned/changed-solid.7z")
        val access = MemoryArchiveAccess(selected, before, testDevice(dest))
        val changed = before.copyOf().apply { this[40] = (this[40].toInt() xor 1).toByte() }
        var mutated = false
        val packedRead = BooleanArray(34)
        access.readAction = { offset, count ->
            // The preflight decoder has copied the complete packed folder but has not yet
            // returned. Stage must decode anew rather than trust this plaintext cache.
            if (!mutated && offset >= 32L && offset + count <= 66L) {
                for (i in (offset - 32L).toInt() until (offset + count - 32L).toInt()) packedRead[i] = true
                if (packedRead.all { it }) {
                    mutated = true
                    access.bytes[40] = changed[40]
                }
            }
        }
        val engine = LowSpaceZipEngine(tmp.newFolder(), archiveAccess = access)
        val result = engine.run(selected, dest)
        assertTrue(mutated)
        assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
        assertArrayEquals(changed, access.bytes)
        assertEquals(0, access.writes)
        assertEquals("one".repeat(100), alreadyThere.readText())
        assertEquals(listOf("one"), dest.list()!!.toList())
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
    }

    @Test
    fun noticesASameLengthTailRewriteAtTheShrinkingNotification() {
        val payload = ByteArray(4096) { 0x31 }
        val archive = tmp.newFile("changed-at-shrinking.zip")
        writeNestedZip(archive, linkedMapOf("one" to payload))
        val changed = archive.readBytes().apply { this[512] = 0x44 }
        val dest = tmp.newFolder()
        val engine = makeEngine()
        val result = engine.run(archive, dest, onProgress = { progress ->
            if (progress.phase == LowSpacePhase.SHRINKING) {
                RandomAccessFile(archive, "rw").use { f -> f.seek(512); f.write(0x44) }
            }
        })
        assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (result as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(changed, archive.readBytes())
        assertArrayEquals(payload, File(dest, "one").readBytes())
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
    }

    @Test
    fun interruptedFirstAndFinalBatchReportRealOutputBytesAfterReopen() {
        for (ext in listOf("zip", "tar")) for (failAt in 1..2) {
            val entries = (0 until MoltBatchWindow.MAX_FILES + 2).associate {
                "dir/file-$it" to ByteArray(27 + it) { byte -> (byte + it).toByte() }
            }
            val archive = tmp.newFile("resume-$failAt.$ext")
            if (ext == "zip") writeNestedZip(archive, LinkedHashMap(entries)) else writeTar(archive, entries.toList())
            val dest = tmp.newFolder()
            val journal = tmp.newFolder()
            val selected = File(tmp.root, "pinned/${archive.name}")
            val access = MemoryArchiveAccess(selected, archive.readBytes(), testDevice(dest))
            var cuts = 0
            val interrupted = LowSpaceZipEngine(journal, archiveAccess = access).run(selected, dest,
                onProgress = { if (it.phase == LowSpacePhase.SHRINKING && ++cuts == failAt) {
                    access.syncAction = { throw java.io.IOException("Interrupted before truncate") }
                } })
            assertTrue("$ext/$failAt $interrupted", interrupted is LowSpaceRunResult.Failed)
            assertEquals(failAt, cuts)
            assertTrue(LowSpaceZipJournal(journal).hasPending())
            access.syncAction = {}
            val events = mutableListOf<LowSpaceProgress>()
            val result = LowSpaceZipEngine(journal, archiveAccess = access).resumePendingJob(onProgress = events::add)
            assertTrue("$ext/$failAt $result", result is LowSpaceRunResult.Completed)
            val expectedBytes = entries.values.sumOf { it.size.toLong() }
            assertEquals(expectedBytes, (result as LowSpaceRunResult.Completed).bytesExtracted)
            assertEquals(entries.size, result.filesExtracted)
            assertEquals(expectedBytes, events.last().bytesDone)
            assertEquals(expectedBytes, events.last().bytesTotal)
            for ((name, bytes) in entries) assertArrayEquals(name, bytes, File(dest, name).readBytes())
            assertFalse(LowSpaceZipJournal(journal).hasPending())
        }
    }

    @Test
    fun oldJournalCountsOnlyProvenOutputBytesOnResume() {
        val state = makeRecoveryFixture()
        // This fixture writes the original v3 journal; it has no cumulative byte field.
        assertFalse(File(state.journalDir, "low-space-zip.state").readLines().any { it.startsWith("outputBytes=") })
        state.writeCut(partial = true)
        val result = state.engine.resumePendingJob()
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        val expected = state.outputBefore.size.toLong() + File(state.destination, "a.txt").length()
        assertEquals(expected, (result as LowSpaceRunResult.Completed).bytesExtracted)
        assertArrayEquals(state.outputBefore, state.output.readBytes())
        assertEquals("remaining member", File(state.destination, "a.txt").readText())
    }

    @Test
    fun cancelsLongDirectoryScansWithoutReadingTheWholeZipOrTarIndex() {
        for (ext in listOf("zip", "tar")) {
            val entries = (0 until 96).associate { "sub/f$it" to byteArrayOf(it.toByte()) }
            val archive = tmp.newFile("cancel-scan.$ext")
            if (ext == "zip") writeNestedZip(archive, LinkedHashMap(entries)) else writeTar(archive, entries.toList())
            val original = archive.readBytes()
            val dest = tmp.newFolder()
            val selected = File(tmp.root, "pinned/${archive.name}")
            val access = MemoryArchiveAccess(selected, original, testDevice(dest))
            val engine = LowSpaceZipEngine(tmp.newFolder(), archiveAccess = access)
            var reads = 0
            access.readAction = { _, _ -> reads++ }
            val plan = engine.inspect(selected, dest, isCancelled = { reads >= 20 })
            assertEquals(ext, LowSpaceFailure.CANCELLED, plan.failure)
            assertEquals(ext, 20, reads)
            reads = 0
            assertTrue(ext, engine.run(selected, dest, isCancelled = { reads >= 20 }) is LowSpaceRunResult.Paused)
            assertEquals(ext, 20, reads)
            assertEquals(ext, 0, access.writes)
            assertArrayEquals(original, access.bytes)
            assertTrue(dest.listFiles()!!.isEmpty())
        }
    }

    @Test
    fun cancelledRecoveryNeverWritesOrClearsTheIntentUntilTheNextExplicitResume() {
        val archive = tmp.newFile("recovery-cancel.zip")
        val payload = ByteArray(1024) { it.toByte() }
        writeNestedZip(archive, linkedMapOf("sub/file" to payload))
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val selected = File(tmp.root, "pinned/recovery-cancel.zip")
        val memory = MemoryArchiveAccess(selected, archive.readBytes(), testDevice(dest))
        memory.syncAction = { throw java.io.IOException("Interrupted before truncate") }
        assertTrue(LowSpaceZipEngine(journal, archiveAccess = memory).run(selected, dest) is LowSpaceRunResult.Failed)
        memory.syncAction = {}
        val snapshot = memory.bytes.clone()
        val writes = memory.writes
        val engine = LowSpaceZipEngine(journal, archiveAccess = memory)
        for (early in listOf(true, false)) {
            var cancelled = early
            memory.readAction = { _, _ -> cancelled = true }
            val events = mutableListOf<LowSpaceProgress>()
            val paused = engine.resumePendingJob(onProgress = events::add, isCancelled = { cancelled })
            assertTrue(paused.toString(), paused is LowSpaceRunResult.Paused)
            assertEquals(0, (paused as LowSpaceRunResult.Paused).filesDone)
            assertEquals(0L, paused.bytesReclaimed)
            assertEquals(LowSpacePhase.PAUSED, events.last().phase)
            assertEquals(writes, memory.writes)
            assertArrayEquals(snapshot, memory.bytes)
            assertTrue(engine.pendingJobStatus() is LowSpacePendingStatus.Pending)
        }
        memory.readAction = { _, _ -> }
        assertTrue(engine.resumePendingJob() is LowSpaceRunResult.Completed)
        assertArrayEquals(payload, File(dest, "sub/file").readBytes())
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
    }

    @Test
    fun pauseDuringRecoveryCommitRenewsGenerationAndKeepsCommittedCounters() {
        val state = makeRecoveryFixture()
        state.writeCut(partial = true)
        val selected = File(tmp.root, "pinned/recovery-checkpoint.zip")
        val access = MemoryArchiveAccess(selected, state.archive.readBytes(), testDevice(state.destination))
        val journal = LowSpaceZipJournal(state.journalDir)
        journal.clear()
        journal.saveIntent(state.intent.copy(archivePath = selected.absolutePath, sourceId = access.identity))
        val engine = LowSpaceZipEngine(state.journalDir, archiveAccess = access)
        val generation = requireNotNull(engine.loadPendingJob()!!.journalGeneration)
        var pause = false
        access.syncAction = { pause = true }
        val events = mutableListOf<LowSpaceProgress>()
        val result = engine.resumePendingJob(
            expectedArchive = selected, expectedDestination = state.destination,
            expectedGeneration = generation, onProgress = events::add, isCancelled = { pause }
        ) as LowSpaceRunResult.Paused
        assertEquals(1, result.filesDone)
        assertEquals(2, result.filesTotal)
        assertEquals(state.intent.reclaimedBytes, result.bytesReclaimed)
        assertEquals(LowSpacePhase.PAUSED, events.last().phase)
        assertEquals(state.outputBefore.size.toLong(), events.last().bytesDone)
        assertEquals(state.intent.newSize, access.length)
        val committed = requireNotNull(engine.loadPendingJob())
        assertEquals(MoltRecoveryStage.COMMITTED_REMAINDER, committed.recoveryStage)
        assertNotEquals(generation, committed.journalGeneration)
        assertArrayEquals(state.outputBefore, state.output.readBytes())

        access.syncAction = {}
        val reopened = LowSpaceZipEngine(state.journalDir, archiveAccess = access)
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (reopened.resumePendingJob(
            expectedArchive = selected, expectedDestination = state.destination, expectedGeneration = generation
        ) as LowSpaceRunResult.Failed).failure)
        val completed = reopened.resumePendingJob(
            expectedArchive = selected, expectedDestination = state.destination, expectedGeneration = committed.journalGeneration
        ) as LowSpaceRunResult.Completed
        assertEquals(2, completed.filesExtracted)
        assertEquals("remaining member", File(state.destination, "a.txt").readText())
        assertNull(reopened.loadPendingJob())
    }

    @Test
    fun tornLargeTrailerChecksUnexpectedBytesBeyondTheFirstChunkBeforeUndoOrRedo() {
        val archive = tmp.newFile("large-index.zip")
        ZipOutputStream(FileOutputStream(archive)).use { zip ->
            for (i in 0 until 130) {
                zip.putNextEntry(ZipEntry("folder/file-$i").apply { comment = "index-comment-".repeat(420) })
                zip.write(i)
                zip.closeEntry()
            }
        }
        val original = archive.readBytes()
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val selected = File(tmp.root, "pinned/large-index.zip")
        val memory = MemoryArchiveAccess(selected, original, testDevice(dest))
        val torn = object : LowSpaceArchiveAccess by memory {
            override fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int) {
                memory.writeFully(offset, buffer, srcOffset, count / 2)
                throw java.io.IOException("Interrupted during trailer write")
            }
        }
        val result = LowSpaceZipEngine(journal, archiveAccess = torn).run(selected, dest)
        assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
        val intent = checkNotNull(LowSpaceZipJournal(journal).loadIntent())
        val index = 256 * 1024 + 9
        assertTrue(intent.patch.size > index)
        val address = Math.toIntExact(intent.boundary) + index
        val saved = memory.bytes[address]
        memory.bytes[address] = (0..255).first {
            it.toByte() != intent.oldPatch[index] && it.toByte() != intent.patch[index]
        }.toByte()
        val reopened = LowSpaceZipEngine(journal, archiveAccess = memory)
        val writes = memory.writes
        val rejected = reopened.rollbackPendingCut(selected, dest)
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (rejected as LowSpaceRecoveryResult.Refused).failure)
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (reopened.resumePendingJob() as LowSpaceRunResult.Failed).failure)
        assertEquals(writes, memory.writes)
        memory.bytes[address] = saved
        assertEquals(LowSpaceRecoveryResult.RolledBack, reopened.rollbackPendingCut(selected, dest))
        assertArrayEquals(original, memory.bytes)
    }

    @Test
    fun pendingStatusChecksEveryPatchChunkWithoutNeedingToMaterializeTheCut() {
        val archive = tmp.newFile()
        val original = ByteArray(3 * 65536 + 7) { (it % 97).toByte() }
        val dest = tmp.newFolder()
        val dir = tmp.newFolder()
        val replacement = original.reversedArray()
        val digest = sha256Hex(original)
        val oldSize = original.size.toLong() + 1
        RandomAccessFile(archive, "rw").use { it.setLength(oldSize) }
        val intent = CutIntent(
            archive.canonicalPath, dest.canonicalPath, directNamedIdentity(archive).toString(), false,
            0L, oldSize, original.size.toLong(), digest, sha256Hex(replacement), sha256Hex(byteArrayOf(0)),
            0, 1, 1, 1, replacement, original, outputs = listOf(CutOutput("one", false, 0, sha256Hex(byteArrayOf())))
        )
        val journal = LowSpaceZipJournal(dir)
        journal.saveIntent(intent)
        val engine = LowSpaceZipEngine(dir)
        assertTrue((engine.pendingJobStatus() as LowSpacePendingStatus.Pending).discardCandidate)
        for ((name, pristine) in listOf("patch" to replacement, "oldpatch" to original)) {
            val file = File(dir, "low-space-zip.$name")
            RandomAccessFile(file, "rw").use { it.seek(pristine.lastIndex.toLong()); it.write(pristine.last().toInt() xor 1) }
            assertTrue(engine.pendingJobStatus() is LowSpacePendingStatus.Unreadable)
            assertTrue(journal.hasPending())
            file.writeBytes(pristine)
        }
        assertTrue(engine.pendingJobStatus() is LowSpacePendingStatus.Pending)
        assertArrayEquals(original, journal.loadIntent()!!.oldPatch)
    }

    @Test
    fun missingOrEditedPublishedFileDuringTrailerSyncKeepsTheCutReversible() {
        for (kind in listOf("zip", "tar")) for (remove in listOf(false, true)) {
            val payload = ByteArray(4096) { (it % 251).toByte() }
            val archive = tmp.newFile("during-sync-$remove.$kind")
            if (kind == "zip") writeNestedZip(archive, linkedMapOf("sub/one" to payload))
            else writeTar(archive, listOf("sub/one" to payload))
            val original = archive.readBytes()
            val dest = tmp.newFolder()
            val selected = File(tmp.root, "pinned/${archive.name}")
            val access = MemoryArchiveAccess(selected, original, testDevice(dest))
            val output = File(dest, "sub/one")
            access.syncAction = {
                if (remove) assertTrue(output.delete()) else output.writeBytes(payload.reversedArray())
                access.syncAction = {}
            }
            val journal = tmp.newFolder()
            val engine = LowSpaceZipEngine(journal, archiveAccess = access)
            val result = engine.run(selected, dest)
            assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
            assertEquals(LowSpaceFailure.VERIFY_FAILED, (result as LowSpaceRunResult.Failed).failure)
            assertEquals(original.size.toLong(), access.length)
            assertTrue(engine.pendingJobStatus() is LowSpacePendingStatus.Pending)
            // A new engine can restore the full original, even if the output is gone or edited.
            val reopened = LowSpaceZipEngine(journal, archiveAccess = access)
            assertEquals(LowSpaceRecoveryResult.RolledBack, reopened.rollbackPendingCut(selected, dest))
            assertArrayEquals(original, access.bytes)
            if (remove) assertFalse(output.exists()) else assertArrayEquals(payload.reversedArray(), output.readBytes())
        }
    }

    @Test
    fun outputReplacedDuringFinalSuffixVerificationCannotConsumeTheOriginal() {
        for (ext in listOf("zip", "tar")) {
            val payload = ByteArray(8192) { (it % 223).toByte() }
            val archive = tmp.newFile("late-output.$ext")
            if (ext == "zip") writeNestedZip(archive, linkedMapOf("sub/x" to payload))
            else writeTar(archive, listOf("sub/x" to payload))
            val original = archive.readBytes()
            val dest = tmp.newFolder()
            val selected = File(tmp.root, "pinned/${archive.name}")
            val access = MemoryArchiveAccess(selected, original, testDevice(dest))
            val target = File(dest, "sub/x").toPath()
            val journal = tmp.newFolder()
            val engine = LowSpaceZipEngine(journal, archiveAccess = access)
            var replaced = false
            access.syncAction = {
                access.readAction = { at, _ ->
                    if (!replaced && at == (if (ext == "zip") 22L else 1024L)) {
                        val replacement = File(dest, "unrelated").toPath()
                        Files.write(replacement, payload.reversedArray())
                        Files.setLastModifiedTime(replacement, Files.getLastModifiedTime(target))
                        Files.move(replacement, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                        replaced = true
                    }
                }
            }
            val result = engine.run(selected, dest)
            assertTrue("Expected a final suffix read for $ext", replaced)
            assertEquals(LowSpaceFailure.VERIFY_FAILED, (result as LowSpaceRunResult.Failed).failure)
            assertEquals(original.size.toLong(), access.length)
            assertTrue(engine.pendingJobStatus() is LowSpacePendingStatus.Pending)
            assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(selected, dest))
            assertArrayEquals(original, access.bytes)
            assertArrayEquals(payload.reversedArray(), Files.readAllBytes(target))
        }
    }

    @Test
    fun outputPathFailureIsNotReportedAsAnUnsafeArchiveMember() {
        val archive = tmp.newFile("valid.zip")
        writeNestedZip(archive, linkedMapOf("sub/payload" to byteArrayOf(1, 2, 3)))
        val before = archive.readBytes()
        val dest = tmp.newFolder()
        val unrelated = tmp.newFolder()
        val link = Files.createSymbolicLink(File(dest, "sub").toPath(), unrelated.toPath())
        val engine = LowSpaceZipEngine(tmp.newFolder())

        val result = engine.run(archive, dest, deleteEmptyZip = false)

        assertEquals(LowSpaceFailure.UNSAFE_DESTINATION, (result as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(before, archive.readBytes())
        assertTrue(Files.isSymbolicLink(link))
        assertTrue(unrelated.list().orEmpty().isEmpty())
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
    }

    @Test
    fun journalSidecarsCannotBeSelectedAsTheInputEvenThroughAnAlias() {
        val journal = tmp.newFolder()
        val selected = File(journal, "low-space-zip.oldpatch")
        writeNestedZip(selected, linkedMapOf("nested/payload" to "safe".toByteArray()))
        val before = selected.readBytes()
        val alias = File(tmp.root, "unused-name.zip").also { Files.createSymbolicLink(it.toPath(), selected.toPath()) }
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        for (choice in listOf(selected, alias)) {
            val result = engine.run(choice, dest)
            assertArrayEquals(before, selected.readBytes())
            assertEquals(LowSpaceFailure.RECOVERY_PATH_CONFLICT, (result as LowSpaceRunResult.Failed).failure)
            assertEquals(LowSpaceFailure.RECOVERY_PATH_CONFLICT, engine.inspect(choice, dest).failure)
            assertFalse(File(dest, "nested/payload").exists())
            assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
        }
    }

    @Test
    fun inputAndPublishedOutputsCannotOverwritePrivateJournalOrRecoveryFiles() {
        val storage = tmp.newFolder()
        val journal = File(storage, "private")
        val dest = storage
        val engine = LowSpaceZipEngine(journal)
        for ((i, name) in listOf(
            "low-space-zip.patch", "low-space-zip.state.tmp", "low-space-zip.oldpatch.tmp",
            "low-space-quarantine-2468/payload", ".molt-backup-2468/payload",
            MoltJournalLock.NAME, MoltJournalLock.NAME.uppercase()
        ).withIndex()) {
            val archive = tmp.newFile("reserved-$i.zip")
            writeNestedZip(archive, linkedMapOf("private/$name" to "user data".toByteArray()))
            val before = archive.readBytes()
            assertEquals(name, LowSpaceFailure.RECOVERY_PATH_CONFLICT, engine.inspect(archive, dest).failure)
            val result = engine.run(archive, dest)
            assertTrue("$name: $result", result is LowSpaceRunResult.Failed)
            assertEquals(name, LowSpaceFailure.RECOVERY_PATH_CONFLICT, (result as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(before, archive.readBytes())
            if (name != MoltJournalLock.NAME) assertFalse(File(journal, name).exists())
            // Stable cooperation is not a recovery artifact or archive payload.
            assertTrue(journal.listFiles()!!.all { it.name == MoltJournalLock.NAME && it.length() == 0L })
        }
        // Identically named files elsewhere and ordinary siblings remain valid payload.
        val allowed = tmp.newFile("allowed.zip")
        writeNestedZip(allowed, linkedMapOf("elsewhere/low-space-zip.patch" to byteArrayOf(1), "private/notes.txt" to byteArrayOf(2)))
        assertTrue(engine.run(allowed, dest, deleteEmptyZip = false) is LowSpaceRunResult.Completed)
        assertArrayEquals(byteArrayOf(1), File(dest, "elsewhere/low-space-zip.patch").readBytes())
        assertArrayEquals(byteArrayOf(2), File(journal, "notes.txt").readBytes())
    }

    @Test
    fun oldPendingEvidenceInsidePrivateBackupNamespaceCannotAuthorizeAResume() {
        val f = makeRecoveryFixture()
        val journal = LowSpaceZipJournal(f.journalDir)
        journal.clear()
        val output = f.intent.outputs!!.single()
        val name = "low-space-quarantine-117/payload"
        val redirected = File(f.journalDir, name).apply { parentFile!!.mkdirs(); writeBytes(f.outputBefore) }
        val old = f.intent.copy(destDir = f.journalDir.canonicalPath, outputs = listOf(output.copy(relativePath = name)))
        journal.saveIntent(old)
        val result = f.engine.resumePendingJob(expectedArchive = f.archive, expectedDestination = f.journalDir)
        assertEquals(LowSpaceFailure.RECOVERY_PATH_CONFLICT, (result as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(f.archiveBefore, f.archive.readBytes())
        assertArrayEquals(f.outputBefore, redirected.readBytes())
        assertTrue(journal.hasPending())
    }

    @Test
    fun rollbackRechecksThePreservedSuffixAfterSyncBeforeClearingEvidence() {
        for (ext in listOf("zip", "tar")) {
            val archive = tmp.newFile("undo-sync.$ext")
            val data = ByteArray(4096) { (it % 223).toByte() }
            if (ext == "zip") writeNestedZip(archive, linkedMapOf("d/a" to data))
            else writeTar(archive, listOf("d/a" to data))
            val original = archive.readBytes()
            val dest = tmp.newFolder()
            val selected = File(tmp.root, "pinned/${archive.name}")
            val access = MemoryArchiveAccess(selected, original, testDevice(dest))
            val dir = tmp.newFolder()
            val engine = LowSpaceZipEngine(dir, archiveAccess = access)
            access.syncAction = { throw java.io.IOException("interrupted before truncate") }
            assertTrue(engine.run(selected, dest) is LowSpaceRunResult.Failed)
            val offset = LowSpaceZipJournal(dir).loadIntent()!!.newSize.toInt() + 7
            access.syncAction = {
                access.bytes[offset] = (original[offset].toInt() xor 1).toByte()
                access.syncAction = {}
            }
            val refused = engine.rollbackPendingCut(selected, dest)
            assertTrue("$ext: $refused", refused is LowSpaceRecoveryResult.Refused)
            assertEquals(LowSpaceFailure.SOURCE_CHANGED, (refused as LowSpaceRecoveryResult.Refused).failure)
            assertTrue(engine.pendingJobStatus() is LowSpacePendingStatus.Pending)
            assertEquals(original.size.toLong(), access.length)
            access.bytes[offset] = original[offset]
            assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(selected, dest))
            assertArrayEquals(original, access.bytes)
            assertArrayEquals(data, File(dest, "d/a").readBytes())
        }
    }

    @Test
    fun preserveIntentUntilProviderTruncateAndSyncedRemainderAreConfirmed() {
        for (noop in listOf(false, true)) {
            val archive = tmp.newFile("provider-$noop.zip")
            val payload = ByteArray(4000) { (it % 193).toByte() }
            writeNestedZip(archive, linkedMapOf("one" to payload))
            val original = archive.readBytes()
            val dest = tmp.newFolder()
            val selected = File(tmp.root, "pinned/provider-$noop.zip")
            val memory = MemoryArchiveAccess(selected, original, testDevice(dest))
            var cutCalled = false
            val faulty = object : LowSpaceArchiveAccess by memory {
                override fun truncate(newLength: Long) {
                    cutCalled = true
                    if (!noop) memory.truncate(newLength)
                }
                override fun sync() {
                    if (cutCalled && !noop) memory.bytes[0] = 0x7f
                }
            }
            val journal = tmp.newFolder()
            val engine = LowSpaceZipEngine(journal, archiveAccess = faulty)
            val result = engine.run(selected, dest)
            assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
            assertTrue(cutCalled)
            assertEquals(LowSpaceFailure.SOURCE_CHANGED, (result as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(payload, File(dest, "one").readBytes())
            assertTrue(engine.pendingJobStatus() is LowSpacePendingStatus.Pending)
            val reopened = LowSpaceZipEngine(journal, archiveAccess = memory)
            if (noop) {
                assertEquals(LowSpaceRecoveryResult.RolledBack, reopened.rollbackPendingCut(selected, dest))
                assertArrayEquals(original, memory.bytes)
            } else {
                assertTrue(reopened.resumePendingJob() is LowSpaceRunResult.Failed)
                assertTrue(reopened.pendingJobStatus() is LowSpacePendingStatus.Pending)
            }
        }
    }

    @Test
    fun verifiesDiscardedSuffixAgainAfterTheNewTrailerIsSynced() {
        val payload = ByteArray(4096) { 0x31 }
        val archive = tmp.newFile("late-rewrite.zip")
        writeNestedZip(archive, linkedMapOf("one" to payload))
        val original = archive.readBytes()
        val changedOffset = 512
        val dest = tmp.newFolder()
        val selected = File(tmp.root, "pinned/late-rewrite.zip")
        val access = MemoryArchiveAccess(selected, original, testDevice(dest))
        access.syncAction = { if (access.bytes.size > changedOffset) access.bytes[changedOffset] = 0x44 }
        val engine = LowSpaceZipEngine(tmp.newFolder(), archiveAccess = access)
        val result = engine.run(selected, dest)
        assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (result as LowSpaceRunResult.Failed).failure)
        assertEquals(original.size.toLong(), access.length)
        assertEquals(0x44.toByte(), access.bytes[changedOffset])
        assertArrayEquals(payload, File(dest, "one").readBytes())
        assertTrue(engine.pendingJobStatus() is LowSpacePendingStatus.Pending)
    }

    @Test
    fun neverIncludesAnUnparsedAppendInTheReclaimedTail() {
        for (format in listOf("zip", "tar")) {
            val archive = tmp.newFile("growing.$format")
            val bytes = "published member".toByteArray()
            if (format == "zip") writeNestedZip(archive, linkedMapOf("one" to bytes))
            else writeTar(archive, listOf("one" to bytes))
            val added = "new bytes from another writer".toByteArray()
            val expected = archive.readBytes() + added
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder(), renameNoReplace = { _, _ ->
                archive.appendBytes(added)
                2 // fall back to the actual exclusive publication path.
            })
            val result = engine.run(archive, dest)
            assertTrue("$format: $result", result is LowSpaceRunResult.Failed)
            assertEquals(LowSpaceFailure.SOURCE_CHANGED, (result as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(expected, archive.readBytes())
            assertArrayEquals(bytes, File(dest, "one").readBytes())
            assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
        }
    }

    @Test
    fun neverUnlinksSameLengthContentWrittenBeforeFinalCleanup() {
        for (format in listOf("zip", "tar")) {
            val archive = tmp.newFile("cleanup.$format")
            val bytes = "keep output".toByteArray()
            if (format == "zip") writeNestedZip(archive, linkedMapOf("one" to bytes))
            else writeTar(archive, listOf("one" to bytes))
            val dest = tmp.newFolder()
            val replacement = ByteArray(if (format == "zip") 22 else 1024) { 0x55 }
            val result = makeEngine().run(archive, dest, deleteEmptyZip = true, onProgress = {
                if (it.phase == LowSpacePhase.CLEANING) {
                    assertEquals(replacement.size.toLong(), archive.length())
                    archive.writeBytes(replacement) // same inode and size, no longer our empty archive
                }
            })
            assertTrue("$format: $result", result is LowSpaceRunResult.Failed)
            assertEquals(LowSpaceFailure.SOURCE_CHANGED, (result as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(replacement, archive.readBytes())
            assertArrayEquals(bytes, File(dest, "one").readBytes())
        }
    }

    @Test
    fun rollbackReparsesTheOriginalGzipTarBeforeRestoringItsPartialHeader() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val bytes = "this member is already published".toByteArray()
        val tar = tmp.newFile("fixture.tar").apply { writeTar(this, listOf("one" to bytes)) }
        val archive = tmp.newFile("interrupted.tar.gz")
        java.util.zip.GZIPOutputStream(archive.outputStream()).use { it.write(tar.readBytes()) }
        val before = archive.readBytes()
        val dest = tmp.newFolder()
        val output = File(dest, "one").apply { writeBytes(bytes) }
        val dir = tmp.newFolder()
        val patch = checkNotNull(MoltFrame.trailer(LowSpaceFormatKind.TAR_GZ))
        val original = before.copyOf(patch.size)
        val id = "${Files.getAttribute(archive.toPath(), "unix:dev")}:${Files.getAttribute(archive.toPath(), "unix:ino")}"
        val intent = CutIntent(archive.canonicalPath, dest.canonicalPath, id, false, 0, before.size.toLong(),
            patch.size.toLong(), sha256Hex(original), sha256Hex(patch), sha256Hex(before.copyOfRange(patch.size, before.size)),
            0, 1, 1, (before.size - patch.size).toLong(), patch, original, LowSpaceFormatKind.TAR_GZ,
            listOf(CutOutput("one", false, bytes.size.toLong(), sha256Hex(bytes))))
        LowSpaceZipJournal(dir).saveIntent(intent)
        RandomAccessFile(archive, "rw").use { it.write(patch, 0, patch.size - 1) }
        val engine = LowSpaceZipEngine(dir)
        assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(archive, dest))
        assertArrayEquals(before, archive.readBytes())
        assertArrayEquals(bytes, output.readBytes())
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
    }

    @Test
    fun rejectsEmptyZipCleanly() {
        val empty = tmp.newFile("empty.zip")
        ZipOutputStream(FileOutputStream(empty)).use { /* empty */ }
        val plan = makeEngine().inspect(empty, tmp.newFolder("empty-out"))
        assertFalse(plan.eligible)
        assertEquals(LowSpaceFailure.EMPTY, plan.failure)
    }
}
