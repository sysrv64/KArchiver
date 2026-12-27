package com.kerneldroid.karchiver.data.lowspace

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MoltStageLedgerTest {
    @get:Rule val tmp = TemporaryFolder()

    private data class Fixture(val source: File, val root: File, val journal: File) {
        fun ledger() = MoltStageLedger(journal)
        fun scope(generation: String? = null) = MoltStageLedger.Scope(
            source.canonicalFile, directNamedIdentity(source.canonicalFile).toString(), root.canonicalFile, generation
        )
        fun records() = File(journal, MoltStageLedger.DIRECTORY).listFiles()?.filter { it.name.endsWith(".ticket") }.orEmpty()
    }

    private fun fixture(): Fixture = Fixture(tmp.newFile("source.zip").canonicalFile, tmp.newFolder().canonicalFile, tmp.newFolder())

    private fun stage(f: Fixture, name: String, size: Long, generation: String? = null): MoltStageLedger.Ticket {
        val created = f.ledger().create(f.scope(generation), File(f.root, name), size)
        created.channel.use {
            if (size >= 3) it.write(ByteBuffer.wrap(byteArrayOf(1, 2, 3)))
            it.force(true)
        }
        return created.ticket
    }

    @Test fun partialOwnedStageReclaimedOnlyForExactCheckpointAndNeverTouchesFinalNames() {
        val f = fixture()
        f.source.writeText("original")
        val generation = "a".repeat(64)
        val stage = stage(f, "final", 4096, generation)
        val actual = stage.file.readBytes()
        assertEquals(4096 + MoltStageLedger.MARKER_BYTES, actual.size)
        assertArrayEquals(stage.marker, actual.copyOfRange(4096, actual.size))
        val final = checkNotNull(stage.target).apply { writeText("user output") }
        val unrelated = File(f.root, ".karchiver-unowned.kpart").apply { writeText("unowned") }
        f.ledger().reclaim(f.scope("b".repeat(64)))
        assertArrayEquals(actual, stage.file.readBytes())
        assertEquals(1, f.records().size)
        f.ledger().reclaim(f.scope(generation))
        assertFalse(stage.file.exists())
        assertTrue(f.records().isEmpty())
        assertEquals("user output", final.readText())
        assertEquals("unowned", unrelated.readText())
        assertEquals("original", f.source.readText())
    }

    @Test fun replacementInodeSymlinkAndSameInodeMarkerTamperAreNeverReclaimed() {
        val f = fixture()
        val replaced = stage(f, "a", 64)
        val linked = stage(f, "b", 64)
        val tampered = stage(f, "c", 64)
        val genuine = stage(f, "d", 64)
        val preserved = File(f.root, "preserved-original-stage")
        val before = replaced.file.readBytes()
        Files.move(replaced.file.toPath(), preserved.toPath(), StandardCopyOption.ATOMIC_MOVE)
        replaced.file.writeBytes(before) // same bytes and token but a different inode
        Files.delete(linked.file.toPath())
        Files.createSymbolicLink(linked.file.toPath(), preserved.toPath())
        RandomAccessFile(tampered.file, "rw").use {
            it.seek(tampered.length)
            it.write(tampered.marker[0].toInt() xor 1)
            it.fd.sync()
        }
        assertEquals(tampered.identity, directNamedIdentity(tampered.file))
        val changed = tampered.file.readBytes()
        f.ledger().reclaim(f.scope())
        assertArrayEquals(before, replaced.file.readBytes())
        assertTrue(Files.isSymbolicLink(linked.file.toPath()))
        assertArrayEquals(before, preserved.readBytes())
        assertArrayEquals(changed, tampered.file.readBytes())
        assertFalse(genuine.file.exists())
        assertEquals(3, f.records().size)
    }

    @Test fun publicationProofAuthenticatesPayloadAndNeverReclaimsUnmarkedStage() {
        val f = fixture()
        val payload = ByteArray(4096) { (it * 3).toByte() }
        val created = f.ledger().create(f.scope(), File(f.root, "final"), payload.size.toLong())
        created.channel.use {
            it.write(ByteBuffer.wrap(payload))
            it.force(true)
        }
        val ticket = created.ticket
        val old = ticket.file.readBytes()
        RandomAccessFile(ticket.file, "rw").use { it.write(0x7f); it.fd.sync() }
        assertEquals(LowSpaceFailure.VERIFY_FAILED, assertThrows(LowSpaceException::class.java) {
            f.ledger().preparePublish(ticket, sha256Hex(payload))
        }.failure)
        assertArrayEquals(old.copyOfRange(payload.size, old.size),
            ticket.file.readBytes().copyOfRange(payload.size, old.size))
        RandomAccessFile(ticket.file, "rw").use { it.write(payload[0].toInt()); it.fd.sync() }
        f.ledger().preparePublish(ticket, sha256Hex(payload))
        assertArrayEquals(payload, ticket.file.readBytes())
        // Model process death after marker removal, before rename. Even inode
        // and digest equality are not authorization to delete this name.
        f.ledger().reclaim(f.scope())
        assertArrayEquals(payload, ticket.file.readBytes())
        assertEquals(1, f.records().size)
        Files.move(ticket.file.toPath(), checkNotNull(ticket.target).toPath())
        f.ledger().reclaim(f.scope())
        assertTrue(f.records().isEmpty())
        assertArrayEquals(payload, checkNotNull(ticket.target).readBytes())
    }

    @Test fun checksumCorruptPrivateEvidenceCannotAuthorizeRemoval() {
        val f = fixture()
        val ticket = stage(f, "final", 100)
        val record = f.records().single()
        val bytes = record.readBytes()
        record.writeBytes(bytes.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() })
        val snapshot = ticket.file.readBytes()
        f.ledger().reclaim(f.scope())
        assertArrayEquals(snapshot, ticket.file.readBytes())
        assertTrue(record.exists())
    }

    @Test fun aMissingPathOnAnAbsentOrReplacedParentDoesNotDiscardOwnershipEvidence() {
        val f = fixture()
        val ticket = stage(f, "final", 64)
        val bytes = ticket.file.readBytes()
        val original = File(f.root.parentFile, "detached-${f.root.name}")
        Files.move(f.root.toPath(), original.toPath(), StandardCopyOption.ATOMIC_MOVE)
        val detached = File(original, ticket.file.name)
        // Unmounted / absent root: the missing path is not proof the payload went away.
        f.ledger().reclaim(f.scope())
        assertEquals(1, f.records().size)
        assertArrayEquals(bytes, detached.readBytes())
        // Another directory on the *same device* can occupy the old mount path.
        assertTrue(f.root.mkdir())
        f.ledger().reclaim(f.scope())
        assertEquals(1, f.records().size)
        assertArrayEquals(bytes, detached.readBytes())
        assertTrue(f.root.delete())
        Files.move(original.toPath(), f.root.toPath(), StandardCopyOption.ATOMIC_MOVE)
        f.ledger().reclaim(f.scope())
        assertFalse(ticket.file.exists())
        assertTrue(f.records().isEmpty())
    }

    @Test fun aSaturatedLedgerCanReclaimOnlyExactOwnedEvidenceAndNamesTheRemainingLimit() {
        val f = fixture()
        val genuine = stage(f, "owned", 64)
        val malformed = File(f.records().single().parentFile, "${UUID.randomUUID()}.ticket").apply {
            writeText("bad checksum; do not remove")
        }
        val unowned = File(f.root, ".karchiver-unowned.kpart").apply { writeText("preserve this") }
        val small = MoltStageLedger(f.journal, 1)
        small.reclaim(f.scope()) // two records exceed the cap, but one exact cleanup is safe
        assertFalse(genuine.file.exists())
        assertEquals(listOf(malformed), f.records())
        assertEquals("preserve this", unowned.readText())
        val refusal = assertThrows(LowSpaceException::class.java) {
            small.create(f.scope(), File(f.root, "another"), 32).channel.close()
        }
        assertEquals(LowSpaceFailure.STAGING_EVIDENCE_LIMIT, refusal.failure)
        assertEquals(listOf(unowned), f.root.listFiles()?.toList())
        assertEquals("bad checksum; do not remove", malformed.readText())
    }

    @Test fun oldVersionOneTicketsStillReclaimProvedPayloadsInTheirExactScope() {
        val f = fixture()
        val ticket = stage(f, "legacy", 64)
        downgradeToVersionOne(f.records().single())
        f.ledger().reclaim(f.scope())
        assertFalse(ticket.file.exists())
        assertTrue(f.records().isEmpty())
    }

    @Test fun legacyMissingNameRetainsEvidenceOutsideExactScopeAndOnAnAbsentParent() {
        val f = fixture()
        val generation = "a".repeat(64)
        val ticket = stage(f, "legacy", 64, generation)
        val record = f.records().single()
        downgradeToVersionOne(record)
        assertTrue(ticket.file.delete()) // Model successful publication with an unretired private ticket.
        f.ledger().reclaim(f.scope("b".repeat(64)))
        assertTrue(record.exists()) // V1 lacks an independent parent binding across scopes.
        val detached = File(f.root.parentFile, "detached-legacy-${f.root.name}")
        Files.move(f.root.toPath(), detached.toPath(), StandardCopyOption.ATOMIC_MOVE)
        f.ledger().reclaim(f.scope(generation))
        assertTrue(record.exists()) // Even the exact scope cannot prove absence on an unavailable parent.
        Files.move(detached.toPath(), f.root.toPath(), StandardCopyOption.ATOMIC_MOVE)
        f.ledger().reclaim(f.scope(generation))
        assertFalse(record.exists()) // Compatibility: exact scope and live same-device canonical parent.
    }

    private fun downgradeToVersionOne(file: File) {
        val body = file.readBytes().copyOfRange(65, file.length().toInt())
        val properties = Properties().apply { load(ByteArrayInputStream(body)) }
        properties.setProperty("version", "1")
        properties.remove("parentDevice")
        properties.remove("parentInode")
        val legacyBody = ByteArrayOutputStream().apply { properties.store(this, "legacy") }.toByteArray()
        file.writeBytes((sha256Hex(legacyBody) + "\n").toByteArray(Charsets.US_ASCII) + legacyBody)
    }

    @Test fun exactMarkerOverheadNeverLeaksIntoRealZeroAlignedAndUnalignedZipFiles() {
        val f = fixture()
        val entries = mapOf("empty" to byteArrayOf(), "aligned" to ByteArray(4096) { 2 },
            "almost-aligned" to ByteArray(4095) { 3 }, "short" to byteArrayOf(4, 5, 6))
        ZipOutputStream(f.source.outputStream()).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name).apply {
                    method = ZipEntry.STORED; size = bytes.size.toLong()
                    crc = CRC32().apply { update(bytes) }.value
                }); zip.write(bytes); zip.closeEntry()
            }
        }
        val engine = LowSpaceZipEngine(f.journal)
        val plan = engine.inspect(f.source, f.root)
        assertTrue(plan.eligible)
        assertTrue(plan.normalRequiredBytes >= (16L * 1024L * 1024L) + 5L * 4096L)
        val result = engine.run(f.source, f.root, deleteEmptyZip = false)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        entries.forEach { (name, bytes) -> assertArrayEquals(bytes, File(f.root, name).readBytes()) }
        assertEquals(entries.size, f.root.listFiles()!!.size)
        assertTrue(f.records().isEmpty())
        assertNull(engine.loadPendingJob())
    }
}
