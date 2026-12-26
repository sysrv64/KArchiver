package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class LowSpaceRar5HiddenTest {
    @get:Rule val tmp = TemporaryFolder()
    private val password = "Molt-RAR-hidden-test"

    private fun fixture() = checkNotNull(javaClass.getResourceAsStream("/molt/hidden-rar5.rar")).use { it.readBytes() }

    private fun source(bytes: ByteArray) = object : RandomAccessSource {
        override val length = bytes.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
        }
        override fun close() = Unit
    }

    private fun ByteArray.hasBytes(pattern: ByteArray): Boolean = (0..size - pattern.size).any { offset ->
        pattern.indices.all { j -> this[offset + j] == pattern[j] }
    }

    private fun expected(i: Int) = ("Molt encrypted RAR member " + i.toString().padStart(2, '0') + "\n").repeat(47).toByteArray()
    private fun fileName(i: Int) = "hidden-folder/item-" + i.toString().padStart(2, '0') + ".txt"
    private fun checkOutputs(dest: File) {
        for (i in 0..69) assertArrayEquals(fileName(i), expected(i), File(dest, fileName(i)).readBytes())
    }

    @Test fun passwordAuthenticatedBeforeCutAndRetainedHeadersRemainCiphertext() {
        if (!LowSpaceRustBridge.isAvailable()) return
        val original = fixture()
        val archive = tmp.newFile("hidden.rar").apply { writeBytes(original) }
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        for ((entered, failure) in listOf(null to LowSpaceFailure.PASSWORD_REQUIRED, "wrong" to LowSpaceFailure.WRONG_PASSWORD)) {
            val plan = engine.inspect(archive, dest, password = entered?.toCharArray())
            assertFalse(plan.toString(), plan.eligible)
            assertTrue(plan.requiresPassword)
            assertEquals(failure, plan.failure)
            val result = engine.run(archive, dest, false, password = entered?.toCharArray())
            assertEquals(result.toString(), failure, (result as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(original, archive.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
            assertNull(engine.loadPendingJob())
        }
        val pw = password.toCharArray()
        // A corrupted encrypted final header must fail even with the password.
        val damaged = original.clone().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        archive.writeBytes(damaged)
        val corrupt = engine.run(archive, dest, false, password = pw)
        assertTrue(corrupt.toString(), corrupt is LowSpaceRunResult.Failed)
        assertArrayEquals(damaged, archive.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
        assertNull(engine.loadPendingJob())
        archive.writeBytes(original)
        val layout = LowSpaceRarFormat.parse(source(original), LowSpaceLimits(), password = password.toByteArray())
        assertNotNull(layout.rarHidden)
        val plan = engine.inspect(archive, dest, password = pw)
        assertTrue(plan.toString(), plan.eligible)
        assertTrue(plan.requiresPassword)
        assertEquals(70, plan.fileCount)
        var pause = false
        val paused = engine.run(archive, dest, false, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) pause = true
        }, isCancelled = { pause }, password = pw)
        assertTrue(paused.toString(), paused is LowSpaceRunResult.Paused)
        assertNotNull(engine.loadPendingJob())
        val retained = archive.readBytes()
        assertTrue(retained.size < original.size)
        assertEquals(LowSpaceFailure.PASSWORD_REQUIRED, engine.inspect(archive, dest).failure)
        val remainder = LowSpaceRarFormat.parse(source(retained), LowSpaceLimits(), password = password.toByteArray())
        assertNotNull(remainder.rarHidden)
        assertEquals(6, remainder.entries.count { !it.isDirectory })
        val boundary = remainder.entries.last().memberEndOffset.toInt()
        assertArrayEquals(original.copyOf(boundary), retained.copyOf(boundary))
        assertFalse(layout.rarHidden!!.originalEnd.contentEquals(remainder.rarHidden!!.originalEnd))
        val retainedNames = remainder.entries.map { it.relativePath }.toSet()
        for (entry in layout.entries.filter { !it.isDirectory }) {
            val output = File(dest, entry.relativePath)
            if (entry.relativePath in retainedNames) {
                assertFalse(output.exists())
                assertFalse(retained.hasBytes(entry.relativePath.toByteArray()))
            } else {
                val i = entry.relativePath.substringAfterLast("item-").substringBefore('.').toInt()
                assertArrayEquals(expected(i), output.readBytes())
            }
        }
        // WAL sidecars may reference already-published paths but no retained
        // plaintext names, password or derived secret.
        for (file in journal.walkTopDown().filter { it.isFile }) {
            val raw = file.readBytes()
            for (charset in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE)) {
                assertFalse(file.name, raw.hasBytes(password.toByteArray(charset)))
                for (name in retainedNames) {
                    assertFalse(file.name, raw.hasBytes(name.substringAfterLast('/').toByteArray(charset)))
                }
            }
        }
        for ((entered, failure) in listOf(null to LowSpaceFailure.PASSWORD_REQUIRED, "wrong" to LowSpaceFailure.WRONG_PASSWORD)) {
            val rejected = LowSpaceZipEngine(journal).resumePendingJob(
                expectedArchive = archive, expectedDestination = dest, password = entered?.toCharArray()
            )
            assertEquals(rejected.toString(), failure, (rejected as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(retained, archive.readBytes())
            assertNotNull(engine.loadPendingJob())
        }
        val done = LowSpaceZipEngine(journal).resumePendingJob(
            expectedArchive = archive, expectedDestination = dest, password = pw
        )
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        checkOutputs(dest)
        val empty = LowSpaceRarFormat.parse(source(archive.readBytes()), LowSpaceLimits(), allowEmpty = true,
            password = password.toByteArray())
        assertTrue(empty.entries.isEmpty())
        assertNotNull(empty.rarHidden)
        assertEquals(LowSpaceFailure.PASSWORD_REQUIRED, engine.inspect(archive, dest).failure)
        assertNull(engine.loadPendingJob())
        pw.fill('\u0000')
    }

    @Test fun aggregateHeaderAndSolidPayloadKdfWorkIsBounded() {
        // Real 70-file independent fixture's default 15-bit records fit.
        LowSpaceRar5Hidden.enforceKdfBudget(15, List(70) { -1 to 15 })
        // Equal payload bytes can nevertheless incur much higher cost for
        // every predecessor of a solid member, or many empty directories.
        fun rejected(headerCycles: Int, members: List<Pair<Int, Int?>>, headers: Int = members.size) {
            try {
                LowSpaceRar5Hidden.enforceKdfBudget(headerCycles, members, headers)
                fail("excessive encrypted RAR work was admitted")
            } catch (e: LowSpaceException) { assertEquals(LowSpaceFailure.UNSUPPORTED_ENCRYPTION, e.failure) }
        }
        rejected(20, List(100) { -1 to 20 })
        rejected(19, List(64) { if (it == 0) -1 to 20 else it to 20 })
        rejected(15, emptyList(), 2200)
    }

    @Test fun officialDirectoryHeavyHiddenArchiveIsRejectedBeforeOutput() {
        if (!LowSpaceRustBridge.isAvailable()) return
        val original = checkNotNull(javaClass.getResourceAsStream("/molt/hidden-rar5-high-work.rar")).use { it.readBytes() }
        val archive = tmp.newFile("high-work.rar").apply { writeBytes(original) }
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        val plan = engine.inspect(archive, dest, password = password.toCharArray())
        assertFalse(plan.toString(), plan.eligible)
        assertEquals(LowSpaceFailure.UNSUPPORTED_ENCRYPTION, plan.failure)
        assertTrue(plan.toString(), plan.failureDetail.orEmpty().contains("KDF work"))
        val rejected = engine.run(archive, dest, false, password = password.toCharArray())
        assertEquals(rejected.toString(), LowSpaceFailure.UNSUPPORTED_ENCRYPTION, (rejected as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(original, archive.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
        assertNull(engine.loadPendingJob())
    }

    @Test fun officialHiddenSolidRar5ReplayPreservesRetainedCiphertextAndCompletes() {
        if (!LowSpaceRustBridge.isAvailable()) return
        val original = checkNotNull(javaClass.getResourceAsStream("/molt/hidden-rar5-solid.rar")).use { it.readBytes() }
        val archive = tmp.newFile("hidden-solid.rar").apply { writeBytes(original) }
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val pw = password.toCharArray()
        val layout = LowSpaceRarFormat.parse(source(original), LowSpaceLimits(), password = password.toByteArray())
        assertTrue(layout.entries.any { it.rarReplayIndex > 0 })
        val engine = LowSpaceZipEngine(journal)
        var paused = false
        val result = engine.run(archive, dest, false, password = pw, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) paused = true
        }, isCancelled = { paused })
        assertTrue(result.toString(), result is LowSpaceRunResult.Paused)
        val retained = archive.readBytes()
        val remaining = LowSpaceRarFormat.parse(source(retained), LowSpaceLimits(), password = password.toByteArray())
        val boundary = remaining.entries.last().memberEndOffset.toInt()
        assertArrayEquals(original.copyOf(boundary), retained.copyOf(boundary))
        assertNotNull(remaining.rarHidden)
        assertFalse(remaining.rarHidden!!.originalEnd.contentEquals(layout.rarHidden!!.originalEnd))
        val invalid = LowSpaceZipEngine(journal).resumePendingJob(expectedArchive = archive, expectedDestination = dest,
            password = "wrong".toCharArray())
        assertEquals(LowSpaceFailure.WRONG_PASSWORD, (invalid as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(retained, archive.readBytes())
        val completed = LowSpaceZipEngine(journal).resumePendingJob(expectedArchive = archive, expectedDestination = dest, password = pw)
        assertTrue(completed.toString(), completed is LowSpaceRunResult.Completed)
        checkOutputs(dest)
        assertNull(engine.loadPendingJob())
        pw.fill('\u0000')
    }

    @Test fun retainedCiphertextMutationAfterPasswordPreflightCannotBecomeCutBaseline() {
        if (!LowSpaceRustBridge.isAvailable()) return
        val original = fixture()
        val layout = LowSpaceRarFormat.parse(source(original), LowSpaceLimits(), password = password.toByteArray())
        val first = layout.entries.first { !it.isDirectory }
        val dest = tmp.newFolder()
        val archive = File(tmp.root, "missing/hidden-race.rar")
        val access = object : LowSpaceArchiveAccess {
            override val archive = archive
            override val inode = 964L
            override val device = (Files.getAttribute(dest.toPath(), "unix:dev") as Number).toLong()
            override val identity = "test:$device:$inode"
            val bytes = original.clone()
            var prefixProofs = 0
            var mutated = false
            var writes = 0
            override val length get() = bytes.size.toLong()
            override fun verifyNamedSource() = true
            override fun close() = Unit
            override fun sync() = Unit
            override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
                // First 46-byte signature+crypt proof follows parse. The
                // second starts after the global encrypted-member preflight.
                // Mutate only a retained payload, not any stamped header.
                if (offset == 0L && count == 46 && ++prefixProofs == 2) {
                    val at = first.dataOffset.toInt()
                    bytes[at] = (bytes[at].toInt() xor 1).toByte()
                    mutated = true
                }
            }
            override fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int) { writes++; error("no source write allowed") }
            override fun truncate(newLength: Long) { writes++; error("no source truncate allowed") }
        }
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal, archiveAccess = access)
        val rejected = engine.run(archive, dest, false, password = password.toCharArray())
        assertTrue(access.mutated)
        assertEquals(rejected.toString(), LowSpaceFailure.SOURCE_CHANGED, (rejected as LowSpaceRunResult.Failed).failure)
        assertEquals(0, access.writes)
        assertEquals(original.size.toLong(), access.length)
        assertTrue(dest.listFiles()!!.isEmpty())
        assertNull(engine.loadPendingJob())
    }

    @Test fun tornEncryptedEndRecoversOrRollsBackOnlyAfterCorrectPassword() {
        if (!LowSpaceRustBridge.isAvailable()) return
        val original = fixture()
        for (rollback in listOf(true, false)) {
            val dest = tmp.newFolder()
            val archive = File(tmp.root, "missing/hidden-rar5.rar")
            val access = object : LowSpaceArchiveAccess {
                override val archive = archive
                override val inode = 962L
                override val device = (Files.getAttribute(dest.toPath(), "unix:dev") as Number).toLong()
                override val identity = "test:$device:$inode"
                var bytes = original.clone()
                var tear = true
                var writes = 0
                override val length get() = bytes.size.toLong()
                override fun verifyNamedSource() = true
                override fun close() = Unit
                override fun sync() = Unit
                override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) =
                    bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count).let { Unit }
                override fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int) {
                    writes++
                    if (tear) {
                        tear = false
                        buffer.copyInto(bytes, offset.toInt(), srcOffset, srcOffset + minOf(13, count))
                        throw java.io.IOException("simulated interrupted encrypted ENDARC write")
                    }
                    buffer.copyInto(bytes, offset.toInt(), srcOffset, srcOffset + count)
                }
                override fun truncate(newLength: Long) {
                    writes++
                    bytes = bytes.copyOf(newLength.toInt())
                }
            }
            val journal = tmp.newFolder()
            val pw = password.toCharArray()
            val first = LowSpaceZipEngine(journal, archiveAccess = access)
            val failure = first.run(archive, dest, false, password = pw)
            assertTrue(failure.toString(), failure is LowSpaceRunResult.Failed)
            assertFalse(access.tear)
            assertNotNull(first.loadPendingJob())
            assertEquals(original.size.toLong(), access.length)
            val interrupted = access.bytes.clone()
            val writes = access.writes
            val reopened = LowSpaceZipEngine(journal, archiveAccess = access)
            for ((entered, why) in listOf(null to LowSpaceFailure.PASSWORD_REQUIRED, "wrong" to LowSpaceFailure.WRONG_PASSWORD)) {
                val bad = reopened.resumePendingJob(password = entered?.toCharArray(), expectedArchive = archive, expectedDestination = dest)
                assertEquals(bad.toString(), why, (bad as LowSpaceRunResult.Failed).failure)
                assertEquals(writes, access.writes)
                assertArrayEquals(interrupted, access.bytes)
                assertNotNull(reopened.loadPendingJob())
            }
            val done = if (rollback) {
                val refused = reopened.rollbackPendingCut(archive, dest)
                assertEquals(LowSpaceFailure.PASSWORD_REQUIRED, (refused as LowSpaceRecoveryResult.Refused).failure)
                assertEquals(writes, access.writes)
                assertArrayEquals(interrupted, access.bytes)
                assertEquals(LowSpaceRecoveryResult.RolledBack, reopened.rollbackPendingCut(archive, dest, password = pw))
                assertArrayEquals(original, access.bytes)
                reopened.run(archive, dest, false, password = pw)
            } else {
                reopened.resumePendingJob(password = pw, expectedArchive = archive, expectedDestination = dest)
            }
            assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
            checkOutputs(dest)
            assertNull(reopened.loadPendingJob())
            pw.fill('\u0000')
        }
    }
}
