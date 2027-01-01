package com.kerneldroid.karchiver.data.lowspace

import android.os.Build
import android.system.Os
import android.system.OsConstants

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import com.kerneldroid.karchiver.data.bestEffort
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
internal class MoltStageLedger(private val journalDir: File, private val recordLimit: Int) {
    constructor(journalDir: File) : this(journalDir, MAX_RECORDS)

    init { require(recordLimit in 1..MAX_RECORDS) }
    internal data class Scope(
        val archive: File, val sourceId: String, val root: File, val generation: String?
    )
    internal data class Ticket(
        val id: String, val scope: Scope, val file: File, val target: File?,
        val identity: DirectSourceIdentity, val length: Long, val marker: ByteArray,
        val parentIdentity: DirectSourceIdentity? = null // V1 records predate directory binding.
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
            throw LowSpaceException(LowSpaceFailure.UNSAFE_STAGING, "Invalid Molt staging path or length")
        }
        ensureDirectory()
        if (records < 0) records = boundedRecordCount()
        if (records >= recordLimit) evidenceLimit()
        val parentIdentity = directoryIdentity(parent) ?: throw LowSpaceException(
            LowSpaceFailure.UNSAFE_STAGING, "Cannot identify the Molt staging directory"
        )
        val channel = FileChannel.open(file.toPath(), StandardOpenOption.CREATE_NEW,
            StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
        var ticket: Ticket? = null
        try {
            val identity = directNamedIdentity(file)
            if (identity.device != parentIdentity.device || directoryIdentity(parent) != parentIdentity) {
                throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Molt staging directory changed before journaling")
            }
            val marker = ByteArray(MARKER_BYTES).also(rng::nextBytes)
            val recorded = Ticket(id, scope, file, target, identity, length, marker, parentIdentity)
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
            bestEffort { channel.close() }
            // A failed marker write cannot authorize an unlink. Preserve
            // unknown files/evidence rather than guessing from the name.
            ticket?.let { bestEffort { abort(it) } }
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
            if (src.length != ticket.length || !src.verifyNamedSource() || !parentMatches(ticket, allowLegacy = true)) {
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
            if (confirmedMissing(ticket, allowLegacy = true)) forget(ticket)
            return
        }
        if (!matches(ticket)) return
        withOwnedFile(ticket, writable = false) { src ->
            if (!hasMarker(src, ticket) || !src.verifyNamedSource() || !validPaths(ticket.scope, ticket.file, ticket.target, ticket.id) ||
                !parentMatches(ticket, allowLegacy = true)) {
                return@withOwnedFile
            }
            Files.delete(path)
            fsyncDir(checkNotNull(ticket.file.parentFile))
            forget(ticket)
        }
    }

    @Synchronized
    fun forgetPublished(ticket: Ticket) {
        if (confirmedMissing(ticket, allowLegacy = true)) forget(ticket)
    }

    /** Scans only bounded private ledger files, never arbitrary output names.
     * Unknown identity, unexpected generation/actor, bad checksum, symlink,
     * marker mismatch and unreadable paths preserve evidence without writes. */
    @Synchronized
    fun reclaim(scope: Scope) {
        if (Files.notExists(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            records = -1
            return
        }
        if (!privateDirectory()) throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Unsafe Molt staging evidence folder")
        records = boundedRecordCount()
        // A bounded pass can retire exact owned evidence even at capacity.
        // Never enumerate beyond the cap or interpret arbitrary output names.
        val names = Files.newDirectoryStream(directory.toPath(), "*.ticket").use { stream ->
            stream.asSequence().take(recordLimit + 1).toList()
        }
        for (path in names) {
            val ticket = runCatching { load(path.toFile()) }.getOrNull() ?: continue
            val sameScope = ticket.scope == scope
            if (Files.notExists(ticket.file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                // A disconnected or replaced directory can make a live
                // temporary appear absent. Keep that ownership evidence.
                if (confirmedMissing(ticket, allowLegacy = sameScope)) bestEffort { forget(ticket) }
                continue
            }
            if (!sameScope) continue
            // Any I/O or ownership failure preserves the record.
            bestEffort { abort(ticket) }
        }
        if (Files.notExists(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            records = -1
            return
        }
        records = boundedRecordCount()
        removeEmptyDirectory()
        if (records > recordLimit) evidenceLimit()
    }

    private fun evidenceLimit(): Nothing = throw LowSpaceException(
        LowSpaceFailure.STAGING_EVIDENCE_LIMIT, "Molt staging evidence is full; unknown payloads and records were preserved"
    )

    private fun directoryIdentity(parent: File): DirectSourceIdentity? = runCatching {
        if (!canonical(parent)) return@runCatching null
        if (Build.VERSION.SDK_INT > 0) {
            val stat = Os.lstat(parent.path)
            if (!OsConstants.S_ISDIR(stat.st_mode)) return@runCatching null
            DirectSourceIdentity(stat.st_dev, stat.st_ino)
        } else {
            val stat = Files.readAttributes(parent.toPath(), "unix:dev,ino,isDirectory", LinkOption.NOFOLLOW_LINKS)
            if (stat["isDirectory"] != true) return@runCatching null
            DirectSourceIdentity((stat["dev"] as Number).toLong(), (stat["ino"] as Number).toLong())
        }
    }.getOrNull()

    private fun parentMatches(ticket: Ticket, allowLegacy: Boolean): Boolean {
        val parent = ticket.file.parentFile ?: return false
        val actual = directoryIdentity(parent) ?: return false
        if (actual.device != ticket.identity.device) return false
        return ticket.parentIdentity?.let { it == actual } ?: allowLegacy
    }

    private fun confirmedMissing(ticket: Ticket, allowLegacy: Boolean): Boolean =
        parentMatches(ticket, allowLegacy) && Files.notExists(ticket.file.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            parentMatches(ticket, allowLegacy)

    private fun matches(ticket: Ticket): Boolean = runCatching {
        withOwnedFile(ticket, writable = false) { it.verifyNamedSource() }
    }.getOrDefault(false)

    /** Partial-output recovery owns its own authoritative WAL. Rebind the
     * exact private ticket, including destination and parent identity. */
    fun partialTicket(id: String, scope: Scope, target: File): Ticket {
        if (!privateDirectory() || UUID.fromString(id).toString() != id) throw LowSpaceException(
            LowSpaceFailure.JOURNAL_CORRUPT, "Invalid partial staging ticket")
        val ticket = load(File(directory, "$id.ticket")).copy(target = target)
        if (ticket.scope != scope || ticket.parentIdentity == null ||
            !validPaths(scope, ticket.file, target, id) || !parentMatches(ticket, allowLegacy = false))
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Partial staging scope changed")
        return ticket
    }

    fun <T> withOwnedFile(ticket: Ticket, writable: Boolean, action: (LowSpaceArchiveAccess) -> T): T {
        if (!validPaths(ticket.scope, ticket.file, ticket.target, ticket.id) || !parentMatches(ticket, allowLegacy = true)) throw LowSpaceException(
            LowSpaceFailure.UNSAFE_STAGING, "Molt staging path changed"
        )
        return openDirectLowSpaceArchive(ticket.file, writable, ticket.identity.toString()).use { source ->
            if (!hasMarker(source, ticket) || !source.verifyNamedSource() || !parentMatches(ticket, allowLegacy = true)) throw LowSpaceException(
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
        if (!canonical(root)) throw LowSpaceException(LowSpaceFailure.UNSAFE_STAGING, "Unsafe Molt staging journal directory")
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
            stream.asSequence().take(recordLimit + 1).count()
        }
    }

    private fun persist(ticket: Ticket) {
        val props = Properties().apply {
            setProperty("version", "2")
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
            val parentIdentity = checkNotNull(ticket.parentIdentity)
            setProperty("parentDevice", parentIdentity.device.toString())
            setProperty("parentInode", parentIdentity.inode.toString())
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
        val version = p.getProperty("version")
        require(p.getProperty("id") == id && when (version) {
            "1" -> p.stringPropertyNames() == FIELDS
            "2" -> p.stringPropertyNames() == FIELDS + setOf("parentDevice", "parentInode")
            else -> false
        })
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
        val identity = DirectSourceIdentity(p.getProperty("device").toLong(), p.getProperty("inode").toLong())
        val parentIdentity = if (version == "2") DirectSourceIdentity(
            p.getProperty("parentDevice").toLong(), p.getProperty("parentInode").toLong()
        ).also { require(it.device == identity.device) } else null
        val ticket = Ticket(id, scope, File(p.getProperty("file")), null, identity, length,
            ByteArray(MARKER_BYTES) { marker.substring(2 * it, 2 * it + 2).toInt(16).toByte() }, parentIdentity)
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
        /** Upper bound for the simultaneously durable tickets of a large ZIP cut.
         * Only the parent and the random staging name appear in each ticket.
         * Allow 1 KiB for fixed keys, checksum, identities and marker. */
        fun ticketAllowance(archive: File, sourceId: String, root: File, paths: Sequence<String>, unit: Long): Long {
            fun escaped(value: String): Long = value.sumOf { c ->
                when {
                    c.code !in 0x20..0x7e -> 6L
                    c in " \\=:#!" -> 2L
                    else -> 1L
                }
            }
            val fixed = 1024L + escaped(archive.absolutePath) + escaped(sourceId) + 2 * escaped(root.absolutePath)
            return paths.sumOf { path ->
                val size = fixed + escaped(path.substringBeforeLast('/', ""))
                if (size > MAX_TICKET_BYTES) {
                    throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "Molt staging ticket exceeds limit")
                }
                LowSpaceZipEngine.blockBytes(size, unit)
            }
        }

        private const val MAX_TICKET_BYTES = 64 * 1024
        private const val MAX_RECORDS = LowSpaceZipJournal.MAX_ATOMIC_OUTPUTS
        private val FIELDS = setOf("version", "id", "archive", "sourceId", "root", "generation",
            "file", "device", "inode", "length", "marker")
        private fun hex(c: Char) = c in '0'..'9' || c in 'a'..'f'
    }
}
