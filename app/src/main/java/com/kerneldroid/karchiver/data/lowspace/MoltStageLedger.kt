package com.kerneldroid.karchiver.data.lowspace

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Properties
import java.util.UUID

/**
 * A known-length payload receives a private random ownership marker at its
 * declared EOF before decoding. The marker and identity must both survive
 * to authorize removal on restart. A path prefix, matching inode alone, or
 * an unmarked temporary is never sufficient. No final output path is removed
 * by this ledger. Compressed streams are measured before staging; the small
 * interval after the marker is removed for publication remains uncovered.
 *
 * State lives in app-private storage, and recovery runs only under Molt's
 * operation lock against the exact selected job/actor/destination. External
 * writers that ignore this lock can still race any pathname operation.
 */
internal class MoltStageLedger(private val journalDir: File) {
    internal data class Scope(
        val archive: File, val sourceId: String, val root: File, val generation: String?
    )
    internal data class Ticket(
        val id: String, val scope: Scope, val file: File, val target: File?,
        val identity: DirectSourceIdentity, val length: Long, val marker: ByteArray
    )
    internal data class Created(val ticket: Ticket, val channel: FileChannel) {
        val file: File get() = ticket.file
    }

    private val directory = File(journalDir, DIRECTORY)
    private val rng = SecureRandom()
    private var records = -1

    /** Create a new, read/write descriptor; never reopen a mutable name to
     * deliver decoded bytes. Persist the exact ticket before writing even
     * its marker, then sync marker+directory before returning to a decoder. */
    @Synchronized
    fun create(scope: Scope, target: File, length: Long): Created {
        val parent = target.parentFile ?: throw IOException("Missing staging directory")
        val id = UUID.randomUUID().toString()
        val file = File(parent, ".karchiver-$id.kpart")
        if (length !in 0..Long.MAX_VALUE - MARKER_BYTES || !validPaths(scope, file, target, id)) {
            throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Invalid Molt staging path or length")
        }
        ensureDirectory()
        if (records < 0) records = boundedRecordCount()
        if (records >= MAX_RECORDS) throw LowSpaceException(
            LowSpaceFailure.IO_ERROR, "Molt staging evidence storage is full; resolve orphan staging files"
        )
        val channel = FileChannel.open(file.toPath(), StandardOpenOption.CREATE_NEW,
            StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
        var ticket: Ticket? = null
        try {
            val identity = directNamedIdentity(file)
            val marker = ByteArray(MARKER_BYTES).also(rng::nextBytes)
            val recorded = Ticket(id, scope, file, target, identity, length, marker)
            ticket = recorded
            persist(recorded)
            records++
            val bytes = ByteBuffer.wrap(marker)
            var offset = length
            while (bytes.hasRemaining()) {
                val n = channel.write(bytes, offset)
                if (n <= 0) throw IOException("Incomplete Molt ownership marker")
                offset += n
            }
            channel.force(true)
            fsyncDir(parent)
            if (!matches(recorded)) throw LowSpaceException(
                LowSpaceFailure.VERIFY_FAILED, "Molt staging ownership changed before writing"
            )
            channel.position(0)
            return Created(recorded, channel)
        } catch (failure: Throwable) {
            runCatching { channel.close() }
            // A failed marker write cannot authorize an unlink. Preserve
            // unknown files/evidence rather than guessing from the name.
            ticket?.let { runCatching { abort(it) } }
            throw failure
        }
    }

    /** Check payload identity/bytes and the marker on the same descriptor,
     * then sync the exact payload length immediately before no-clobber publish.
     * The caller must not write more data after this point. */
    fun preparePublish(ticket: Ticket, expectedDigest: String, modifiedMillis: Long? = null) {
        withOwnedFile(ticket, writable = true) { src ->
            val digest = sha256Digest()
            val buffer = ByteArray(64 * 1024)
            try {
                var at = 0L
                while (at < ticket.length) {
                    val count = minOf(buffer.size.toLong(), ticket.length - at).toInt()
                    src.readFully(at, buffer, 0, count)
                    digest.update(buffer, 0, count)
                    at += count
                }
            } finally {
                buffer.fill(0)
            }
            if (digest.digest().toHex() != expectedDigest || !hasMarker(src, ticket) || !src.verifyNamedSource()) {
                throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Molt staged payload or ownership changed")
            }
            src.truncate(ticket.length)
            if (modifiedMillis != null && src.verifyNamedSource()) {
                MoltFileTimes.NewFileTimestamp(ticket.identity, modifiedMillis).restore(ticket.file, ticket.length)
            }
            src.sync()
            if (src.length != ticket.length || !src.verifyNamedSource()) {
                throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Molt staged marker removal was not confirmed")
            }
        }
    }

    /** Explicit in-process abort and crash cleanup share the same proof. A
     * successful publication has no temp name; only its record is dropped.
     * If a replacement occupies that name, never unlink or hide it. */
    @Synchronized
    fun abort(ticket: Ticket) {
        val path = ticket.file.toPath()
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
            forget(ticket)
            return
        }
        if (!matches(ticket)) return
        withOwnedFile(ticket, writable = false) { src ->
            if (!hasMarker(src, ticket) || !src.verifyNamedSource() || !validPaths(ticket.scope, ticket.file, ticket.target, ticket.id)) {
                return@withOwnedFile
            }
            Files.delete(path)
            fsyncDir(checkNotNull(ticket.file.parentFile))
            forget(ticket)
        }
    }

    @Synchronized
    fun forgetPublished(ticket: Ticket) {
        if (Files.notExists(ticket.file.toPath(), LinkOption.NOFOLLOW_LINKS)) forget(ticket)
    }

    /** Scans only bounded private ledger files, never arbitrary output names.
     * Unknown identity, unexpected generation/actor, bad checksum, symlink,
     * marker mismatch and unreadable paths preserve evidence without writes. */
    @Synchronized
    fun reclaim(scope: Scope) {
        if (Files.notExists(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        if (!privateDirectory()) throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Unsafe Molt staging evidence folder")
        records = boundedRecordCount()
        val names = Files.newDirectoryStream(directory.toPath(), "*.ticket").use { stream ->
            stream.asSequence().take(MAX_RECORDS + 1).toList()
        }
        if (names.size > MAX_RECORDS) throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Oversized Molt staging evidence")
        for (path in names) {
            val ticket = runCatching { load(path.toFile()) }.getOrNull() ?: continue
            // A missing temp name cannot conceal a live payload. Forget
            // only this private record, not any output.
            if (Files.notExists(ticket.file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                forget(ticket)
                continue
            }
            if (ticket.scope.archive != scope.archive || ticket.scope.sourceId != scope.sourceId ||
                ticket.scope.root != scope.root || ticket.scope.generation != scope.generation
            ) continue
            // Any I/O or ownership failure preserves the record.
            runCatching { abort(ticket) }
        }
        removeEmptyDirectory()
    }

    private fun matches(ticket: Ticket): Boolean = runCatching {
        withOwnedFile(ticket, writable = false) { it.verifyNamedSource() }
    }.getOrDefault(false)

    private inline fun <T> withOwnedFile(ticket: Ticket, writable: Boolean, action: (LowSpaceArchiveAccess) -> T): T {
        if (!validPaths(ticket.scope, ticket.file, ticket.target, ticket.id)) throw LowSpaceException(
            LowSpaceFailure.UNSAFE_PATH, "Molt staging path changed"
        )
        return openDirectLowSpaceArchive(ticket.file, writable, ticket.identity.toString()).use { source ->
            if (!hasMarker(source, ticket) || !source.verifyNamedSource()) throw LowSpaceException(
                LowSpaceFailure.VERIFY_FAILED, "Molt ownership marker changed"
            )
            action(source)
        }
    }

    private fun hasMarker(source: LowSpaceArchiveAccess, ticket: Ticket): Boolean {
        if (source.length != ticket.length + MARKER_BYTES) return false
        val actual = ByteArray(MARKER_BYTES)
        source.readFully(ticket.length, actual, 0, actual.size)
        return MessageDigest.isEqual(actual, ticket.marker)
    }

    private fun validPaths(scope: Scope, file: File, target: File?, id: String): Boolean = runCatching {
        val root = scope.root
        val parent = checkNotNull(file.parentFile)
        val rootPath = root.toPath()
        canonical(root) && canonical(parent) && file.isAbsolute &&
            file.toPath().normalize() == file.toPath() &&
            parent.toPath().startsWith(rootPath) &&
            file.name == ".karchiver-$id.kpart" && file != scope.archive &&
            (target == null || (target.isAbsolute && target.toPath().normalize() == target.toPath() &&
                target.parentFile == parent && file != target && target.toPath().startsWith(rootPath))) &&
            scope.archive.isAbsolute &&
            scope.archive.toPath().normalize() == scope.archive.toPath()
    }.getOrDefault(false)

    private fun canonical(file: File): Boolean = file.isAbsolute && file.toPath().normalize() == file.toPath() &&
        file.canonicalFile == file && !Files.isSymbolicLink(file.toPath())

    private fun privateDirectory(): Boolean = canonical(journalDir.absoluteFile) && canonical(directory.absoluteFile) &&
        Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun ensureDirectory() {
        val root = journalDir.absoluteFile
        if (!canonical(root)) throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Unsafe Molt staging journal directory")
        val missing = generateSequence(root) { it.parentFile }.takeWhile {
            Files.notExists(it.toPath(), LinkOption.NOFOLLOW_LINKS)
        }.toList()
        Files.createDirectories(root.toPath())
        for (entry in missing) entry.parentFile?.let(::fsyncDir)
        if (Files.notExists(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(directory.toPath())
            fsyncDir(root)
        }
        if (!privateDirectory()) throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Unsafe Molt staging ledger")
    }

    private fun boundedRecordCount(): Int {
        // The exact private namespace is bounded; malformed files still cost
        // a slot so an unbounded scan cannot be induced by a damaged ledger.
        return Files.newDirectoryStream(directory.toPath(), "*.ticket").use { stream ->
            stream.asSequence().take(MAX_RECORDS + 1).count()
        }
    }

    private fun persist(ticket: Ticket) {
        val props = Properties().apply {
            setProperty("version", "1")
            setProperty("id", ticket.id)
            setProperty("archive", ticket.scope.archive.path)
            setProperty("sourceId", ticket.scope.sourceId)
            setProperty("root", ticket.scope.root.path)
            setProperty("generation", ticket.scope.generation ?: "fresh:${ticket.id}")
            setProperty("file", ticket.file.path)
            // The eventual output basename is only a live in-memory
            // binding, never private recovery metadata. In particular, do
            // not persist a hidden archive member's unpublished name.
            setProperty("device", ticket.identity.device.toString())
            setProperty("inode", ticket.identity.inode.toString())
            setProperty("length", ticket.length.toString())
            setProperty("marker", ticket.marker.toHex())
        }
        val body = ByteArrayOutputStream().apply { props.store(this, "Molt staged payload marker") }.toByteArray()
        if (body.size > MAX_TICKET_BYTES - 65) throw IOException("Oversized Molt staging record")
        val checksum = (sha256Hex(body) + "\n").toByteArray(StandardCharsets.US_ASCII)
        val temp = File(directory, "${ticket.id}.tmp")
        val final = File(directory, "${ticket.id}.ticket")
        FileChannel.open(temp.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { out ->
            for (bytes in listOf(checksum, body)) {
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) if (out.write(buffer) <= 0) throw IOException("Incomplete Molt staging record")
            }
            out.force(true)
        }
        // A unique random ID cannot replace an earlier record. This directory
        // is private and serialized by the operation lock.
        Files.move(temp.toPath(), final.toPath(), StandardCopyOption.ATOMIC_MOVE)
        fsyncDir(directory)
    }

    private fun load(file: File): Ticket {
        val id = file.name.removeSuffix(".ticket")
        require(UUID.fromString(id).toString() == id)
        if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) throw IOException("Invalid Molt stage record")
        val bytes = Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
            val size = Files.size(file.toPath()).takeIf { it in 66L..MAX_TICKET_BYTES.toLong() }
                ?: throw IOException("Invalid Molt stage record length")
            ByteArray(size.toInt()).also { data ->
                java.io.DataInputStream(input).readFully(data)
                if (input.read() >= 0) throw IOException("Changed Molt stage record")
            }
        }
        if (bytes[64] != '\n'.code.toByte()) throw IOException("Invalid Molt stage checksum")
        val body = bytes.copyOfRange(65, bytes.size)
        if (String(bytes, 0, 64, StandardCharsets.US_ASCII) != sha256Hex(body)) throw IOException("Molt stage checksum mismatch")
        val p = Properties().apply { load(ByteArrayInputStream(body)) }
        require(p.stringPropertyNames() == FIELDS && p.getProperty("version") == "1" && p.getProperty("id") == id)
        val generation = p.getProperty("generation").let {
            if (it == "fresh:$id") null else it.takeIf { value -> value.length == 64 && value.all(::hex) }
                ?: throw IOException("Invalid Molt stage generation")
        }
        val sourceId = p.getProperty("sourceId").takeIf { it.isNotEmpty() } ?: throw IOException("Missing Molt stage source")
        val scope = Scope(File(p.getProperty("archive")), sourceId, File(p.getProperty("root")), generation)
        val length = p.getProperty("length").toLong().takeIf { it in 0..Long.MAX_VALUE - MARKER_BYTES }
            ?: throw IOException("Invalid Molt stage payload size")
        val marker = p.getProperty("marker")
        require(marker.length == 2 * MARKER_BYTES && marker.all(::hex))
        val ticket = Ticket(id, scope, File(p.getProperty("file")), null,
            DirectSourceIdentity(p.getProperty("device").toLong(), p.getProperty("inode").toLong()), length,
            ByteArray(MARKER_BYTES) { marker.substring(2 * it, 2 * it + 2).toInt(16).toByte() })
        if (!validPaths(scope, ticket.file, ticket.target, id)) throw IOException("Invalid Molt staging paths")
        return ticket
    }

    private fun forget(ticket: Ticket) {
        val file = File(directory, "${ticket.id}.ticket")
        // Only remove the exact private record (the filesystem namespace is
        // never interpreted as an output path).
        if (privateDirectory() && Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            Files.deleteIfExists(file.toPath())
        ) {
            if (records > 0) records--
            fsyncDir(directory)
            removeEmptyDirectory()
        }
    }

    /** Leave no private staging artifact after a clean batch. Unknown names
     * or a failed deletion stay untouched; there is never recursive cleanup. */
    private fun removeEmptyDirectory() {
        if (records != 0 || !privateDirectory()) return
        val empty = Files.newDirectoryStream(directory.toPath()).use { !it.iterator().hasNext() }
        if (empty) {
            Files.delete(directory.toPath())
            fsyncDir(journalDir)
            records = -1
        }
    }

    companion object {
        const val DIRECTORY = "low-space-zip.staging"
        const val MARKER_BYTES = 32
        private const val MAX_TICKET_BYTES = 64 * 1024
        private const val MAX_RECORDS = LowSpaceZipJournal.MAX_ATOMIC_OUTPUTS
        private val FIELDS = setOf("version", "id", "archive", "sourceId", "root", "generation",
            "file", "device", "inode", "length", "marker")
        private fun hex(c: Char) = c in '0'..'9' || c in 'a'..'f'
    }
}
