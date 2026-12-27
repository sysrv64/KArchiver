package com.kerneldroid.karchiver.data.lowspace

import java.io.*
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

/** Distinct authoritative format in the existing WAL name. Older readers
 * fail closed, rather than treating a partially retired source as untracked. */
internal class MoltPartialJournal(private val directory: File) {
    enum class Phase { CREATE, READY, CUT, PUBLISH, CLEANUP, DELETE }
    data class Frame(val packedStart: Long, val packedEnd: Long, val start: Long, val end: Long,
                     val packedSha: String, val decodedSha: String)
    data class Record(val archive: File, val dest: File, val sourceId: String, val parentId: String,
                      val token: String, val ticket: String?, val phase: Phase, val remaining: Int,
                      val delete: Boolean, val fullSha: String, val firstBefore: ByteArray,
                      val frames: List<Frame>, val modified: Long?, val generation: String = "",
                      val kind: LowSpaceFormatKind = LowSpaceFormatKind.GZIP) {
        val total get() = frames.last().end
        val sourceSize get() = frames.last().packedEnd
        val target get() = File(dest, archive.name.substringBeforeLast('.'))
        val scope get() = MoltStageLedger.Scope(archive, sourceId, dest, token)
        val stage get() = ticket?.let { File(dest, ".karchiver-$it.kpart") }
        fun pending(): PendingLowSpaceJob {
            val staged = when (phase) {
                Phase.CREATE -> 0L
                Phase.READY -> total - frames[remaining - 1].end
                Phase.CUT -> total - frames[remaining - 1].start
                else -> total
            }
            val published = phase == Phase.CLEANUP || phase == Phase.DELETE
            val retired = sourceSize - frames[remaining - 1].packedEnd
            return PendingLowSpaceJob(archive.path, dest.path, if (published) 1 else 0, 1,
                if (published) 0 else remaining, retired, delete, kind,
                sourceId, generation, if (phase == Phase.CUT) MoltRecoveryStage.CUT_INTENT else MoltRecoveryStage.COMMITTED_REMAINDER,
                staged, true, phase == Phase.DELETE, partialOutputPath = stage?.path, partialTargetPath = target.path,
                partialOutput = true)
        }
    }

    private val state = File(directory, "low-space-zip.state")
    private val temp = File(directory, "low-space-zip.state.tmp")
    private val progress = File(directory, "low-space-zip.progress")
    private val presence = File(directory, PRESENCE)
    private val presenceTemp = File(directory, "$PRESENCE.tmp")
    private fun bad(detail: String): Nothing = throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, detail)
    fun recognizes(): Boolean = !Files.notExists(presence.toPath(),LinkOption.NOFOLLOW_LINKS) || stateMagic()
    private fun stateMagic(): Boolean = stateVersion() != 0
    private fun stateVersion(): Int {
        if (!Files.isRegularFile(state.toPath(), LinkOption.NOFOLLOW_LINKS)) return 0
        return Files.newInputStream(state.toPath(), LinkOption.NOFOLLOW_LINKS).use { inStream ->
            try {
                val magic = ByteArray(MAGIC.size).also { DataInputStream(inStream).readFully(it) }
                when {
                    magic.contentEquals(MAGIC) -> 1
                    magic.contentEquals(MAGIC_V2) -> 2
                    else -> 0
                }
            } catch (_: EOFException) { 0 }
        }
    }
    fun read(): Record {
        val version = stateVersion()
        if (version == 0) bad("Missing or damaged partial-output WAL; preserve the private stage")
        val magic = if (version == 1) MAGIC else MAGIC_V2
        val n = Files.size(state.toPath())
        if (n !in (MAGIC.size + 65L)..MAX_BYTES.toLong()) bad("Invalid partial-output WAL size")
        val bytes = Files.newInputStream(state.toPath(), LinkOption.NOFOLLOW_LINKS).use { stream ->
            ByteArray(n.toInt()).also { DataInputStream(stream).readFully(it); if (stream.read() >= 0) bad("Changed partial WAL") }
        }
        if (!bytes.copyOfRange(0,MAGIC.size).contentEquals(magic) || bytes[MAGIC.size+64] != 10.toByte()) bad("Invalid partial WAL header")
        val body = bytes.copyOfRange(MAGIC.size+65,bytes.size)
        val generation = sha256Hex(body)
        if (String(bytes,MAGIC.size,64,Charsets.US_ASCII) != generation) bad("Partial WAL checksum mismatch")
        return DataInputStream(body.inputStream()).use { input ->
            // V1 is the exact historic GZIP layout. V2 binds the codec in the
            // checksummed body; old readers recognize the presence fence but
            // cannot interpret or discard this new partial-output transaction.
            val kind = if (version == 1) LowSpaceFormatKind.GZIP else {
                val codec = input.readUTF()
                LowSpaceFormatKind.entries.firstOrNull { it.name == codec && it.standaloneFrame }
                    ?: bad("Unknown partial frame codec")
            }
            val archive = File(input.readUTF()); val dest = File(input.readUTF())
            val sourceId = input.readUTF(); val parentId = input.readUTF(); val token = input.readUTF()
            val ticket = input.readUTF().ifEmpty { null }
            val phase = Phase.entries.getOrNull(input.readUnsignedByte()) ?: bad("Invalid partial phase")
            val remaining = input.readInt(); val delete = input.readBoolean(); val fullSha = input.readUTF()
            val modified = input.readLong().takeUnless { it == Long.MIN_VALUE }
            val firstBefore = ByteArray(checkNotNull(MoltFrame.trailer(kind)).size).also(input::readFully)
            val count = input.readInt()
            if (count !in 2..MAX_FRAMES) bad("Invalid partial frame count")
            val frames = List(count) {
                Frame(input.readLong(), input.readLong(), input.readLong(), input.readLong(), input.readUTF(), input.readUTF())
            }
            UUID.fromString(input.readUTF())
            if (input.read() != -1) bad("Trailing partial WAL data")
            Record(archive,dest,sourceId,parentId,token,ticket,phase,remaining,delete,fullSha,firstBefore,frames,modified,generation,kind).also {
                validate(it)
                if (!Files.notExists(presence.toPath(),LinkOption.NOFOLLOW_LINKS)) verifyPresence(it.token)
            }
        }
    }

    fun save(record: Record): Record {
        validate(record)
        if (directory.absoluteFile.canonicalFile != directory.absoluteFile ||
            Files.isSymbolicLink(directory.toPath())) bad("Unsafe partial journal directory")
        if (!directory.exists()) { Files.createDirectories(directory.toPath()); directory.parentFile?.let(::fsyncDir) }
        if (!Files.notExists(progress.toPath(), LinkOption.NOFOLLOW_LINKS) ||
            (!Files.notExists(state.toPath(), LinkOption.NOFOLLOW_LINKS) && !stateMagic())) bad("Other recovery state exists")
        if (!Files.notExists(state.toPath(), LinkOption.NOFOLLOW_LINKS) && read().generation != record.generation)
            bad("Partial WAL generation changed before update")
        // A torn private temporary never authorizes a source mutation.
        if (!Files.notExists(temp.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(temp.toPath(), LinkOption.NOFOLLOW_LINKS)) bad("Unsafe partial temporary WAL")
            Files.delete(temp.toPath())
        }
        val version2 = record.kind != LowSpaceFormatKind.GZIP
        val body = ByteArrayOutputStream().apply {
            DataOutputStream(this).use { out ->
                if (version2) out.writeUTF(record.kind.name)
                out.writeUTF(record.archive.path); out.writeUTF(record.dest.path); out.writeUTF(record.sourceId)
                out.writeUTF(record.parentId); out.writeUTF(record.token); out.writeUTF(record.ticket.orEmpty())
                out.writeByte(record.phase.ordinal); out.writeInt(record.remaining); out.writeBoolean(record.delete)
                out.writeUTF(record.fullSha); out.writeLong(record.modified ?: Long.MIN_VALUE); out.write(record.firstBefore)
                out.writeInt(record.frames.size)
                record.frames.forEach { f ->
                    out.writeLong(f.packedStart); out.writeLong(f.packedEnd); out.writeLong(f.start); out.writeLong(f.end)
                    out.writeUTF(f.packedSha); out.writeUTF(f.decodedSha)
                }
                out.writeUTF(UUID.randomUUID().toString())
            }
        }.toByteArray()
        val generation = sha256Hex(body)
        val data = (if (version2) MAGIC_V2 else MAGIC) + "$generation\n".toByteArray(Charsets.US_ASCII) + body
        if (data.size > MAX_BYTES) bad("Partial WAL exceeds bounded size")
        FileChannel.open(temp.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { c ->
            val b = ByteBuffer.wrap(data)
            while (b.hasRemaining()) if (c.write(b) <= 0) bad("Failed to write partial WAL")
            c.force(true)
        }
        Files.move(temp.toPath(), state.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        fsyncDir(directory)
        ensurePresence(record.token)
        return record.copy(generation = generation)
    }
    fun finish(record: Record) {
        if (read().generation != record.generation) bad("Partial WAL generation changed")
        // Only after verified final publication and source cleanup. If
        // interrupted between unlinks, the valid state still blocks mutation.
        if (!Files.notExists(presence.toPath(),LinkOption.NOFOLLOW_LINKS)) {
            verifyPresence(record.token)
            Files.delete(presence.toPath()); fsyncDir(directory)
        }
        Files.delete(state.toPath()); fsyncDir(directory)
    }
    private fun verifyPresence(token:String) {
        if (!Files.isRegularFile(presence.toPath(),LinkOption.NOFOLLOW_LINKS) ||
            Files.size(presence.toPath())!=64L) bad("Partial recovery presence marker damaged")
        val actual=Files.newInputStream(presence.toPath(),LinkOption.NOFOLLOW_LINKS).use { stream ->
            ByteArray(64).also { DataInputStream(stream).readFully(it); if(stream.read()!=-1) bad("Changed partial presence marker") }
        }
        if (String(actual,Charsets.US_ASCII)!=token) bad("Partial recovery presence token changed")
    }
    fun ensurePresence(token:String) {
        if (Files.notExists(presence.toPath(),LinkOption.NOFOLLOW_LINKS)) {
            // Initial authoritative state was already synced and no source
            // mutation is admitted before this marker is synced too.
            if (!Files.notExists(presenceTemp.toPath(),LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(presenceTemp.toPath(),LinkOption.NOFOLLOW_LINKS)) bad("Unsafe partial presence temporary")
                Files.delete(presenceTemp.toPath())
            }
            FileChannel.open(presenceTemp.toPath(),StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS).use { c ->
                val b=ByteBuffer.wrap(token.toByteArray(Charsets.US_ASCII))
                while(b.hasRemaining()) if(c.write(b)<=0) bad("Incomplete partial recovery marker")
                c.force(true)
            }
            Files.move(presenceTemp.toPath(),presence.toPath(),StandardCopyOption.ATOMIC_MOVE)
            fsyncDir(directory)
        }
        verifyPresence(token)
    }

    private fun validate(r: Record) {
        fun sha(s: String) = s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' }
        fun identity(s: String) = s.split(':').let { it.size == 2 && it.all { p -> p.toLongOrNull() != null } }
        if (!r.kind.standaloneFrame) bad("Invalid partial frame codec")
        val expected = checkNotNull(MoltFrame.trailer(r.kind)).size
        if (!r.archive.isAbsolute || !r.dest.isAbsolute || r.archive.toPath().normalize()!=r.archive.toPath() ||
            r.dest.toPath().normalize()!=r.dest.toPath() || !identity(r.sourceId) || !identity(r.parentId) ||
            !sha(r.token) || !sha(r.fullSha) || r.frames.size !in 2..MAX_FRAMES ||
            r.remaining !in 1..r.frames.size || r.firstBefore.size != expected ||
            (r.phase==Phase.CREATE) != (r.ticket==null) ||
            (r.phase==Phase.CREATE && r.remaining!=r.frames.size) ||
            (r.phase==Phase.CUT && r.remaining<2) ||
            (r.phase in listOf(Phase.PUBLISH,Phase.CLEANUP,Phase.DELETE) && r.remaining!=1) ||
            (r.phase==Phase.DELETE && !r.delete)) bad("Invalid partial recovery geometry")
        r.ticket?.let { if (UUID.fromString(it).toString()!=it) bad("Invalid partial ticket") }
        val name=r.archive.name.substringBeforeLast('.', "")
        if (name.isEmpty() || LowSpaceZipFormat.sanitizeRelativePath(name,false)!=name || r.target==r.archive) bad("Invalid partial target")
        var packed=0L; var decoded=0L
        for (f in r.frames) {
            if (f.packedStart!=packed || f.start!=decoded || f.packedEnd-packed<=expected ||
                f.end<=decoded || !sha(f.packedSha) || !sha(f.decodedSha)) bad("Invalid partial frame geometry")
            packed=f.packedEnd; decoded=f.end
        }
        if (decoded > Long.MAX_VALUE - MoltStageLedger.MARKER_BYTES ||
            !withinWork(packed,decoded,r.frames.size)) bad("Partial output or repeated verification work exceeds budget")
    }
    companion object {
        const val PRESENCE = "low-space-zip.partial"
        private val MAGIC = "MLTPART1\n".toByteArray(Charsets.US_ASCII)
        private val MAGIC_V2 = "MLTPART2\n".toByteArray(Charsets.US_ASCII)
        private const val MAX_BYTES = 256*1024
        const val MAX_FRAMES = 128
        private const val MAX_REPLAY_WORK = 64L * 1024 * 1024 * 1024
        fun withinWork(packed:Long,decoded:Long,count:Int):Boolean =
            count in 2..MAX_FRAMES && packed>0 && decoded>0 &&
                packed <= MAX_REPLAY_WORK/count && decoded <= MAX_REPLAY_WORK/count-packed
    }
}
