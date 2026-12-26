package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Bounded, password-authenticated RAR5 header projection.
 *
 * The ordinary RAR5 parser remains the authority for member flags, CRC/hash,
 * paths, dictionary sizes, encryption records, and solid dependencies. This
 * layer only unwraps encrypted headers into an ephemeral read-only projection
 * and maps its validated geometry back to the original ciphertext extents.
 * Neither the projection nor a password/key is written to the archive or WAL.
 */
internal interface RarHiddenHeader {
    val prefix: ByteArray
    val originalEnd: ByteArray
    val proof: LowSpaceRar5Hidden.Proof
    fun trailer(password: ByteArray?, checkCancelled: () -> Unit): ByteArray
}

internal object LowSpaceRar5Hidden {
    private val signature = byteArrayOf(82, 97, 114, 33, 26, 7, 1, 0)
    private const val MAX_HEADER = 65536
    private const val MAX_HEADERS = 16384
    // Existing v4 full-prefix recovery proof is deliberately bounded.
    private const val MAX_PREFIX_WORK = 8L * 1024 * 1024 * 1024
    // The RAR5 KDF performs 2^cycles plus its two 16-round extensions.
    // A byte-light archive can still be prohibitively expensive when every
    // file derives another key, especially under repeated solid replay.
    private const val MAX_KDF_WORK = 1L shl 29

    internal fun kdfRounds(cycles: Int): Long {
        if (cycles !in 0..20) unsupported("RAR5 password work factor exceeds the bounded limit")
        return (1L shl cycles) + 32L
    }

    internal fun enforceKdfBudget(headerCycles: Int, members: List<Pair<Int, Int?>>, headerCount: Int = members.size, maxWork: Long = MAX_KDF_WORK) {
        val headerRounds = kdfRounds(headerCycles)
        // Account for inspection, initial parse, header construction, native
        // frame parsing and retained-prefix verification. Assume one-file
        // cuts, even though ordinary independent files are batched.
        var work = headerRounds * (8L + 8L * headerCount)
        var dependencyRounds = 0L
        for ((replayIndex, cycles) in members) {
            val payloadRounds = cycles?.let(::kdfRounds) ?: 0L
            if (replayIndex < 0) dependencyRounds = 0
            dependencyRounds += payloadRounds
            // Native preflight, staging, existing-output verification and
            // recovery may each need a fresh decode of the dependency chain.
            work += 4L * dependencyRounds
            if (work > maxWork) unsupported("Encrypted RAR5 KDF work exceeds its cumulative budget")
        }
        if (work > maxWork) unsupported("Encrypted RAR5 KDF work exceeds its cumulative budget")
    }

    private fun invalid(detail: String = "Invalid encrypted RAR5 header"): Nothing =
        throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, detail)

    private fun unsupported(detail: String): Nothing =
        throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_ENCRYPTION, detail)

    private class Cursor(private val bytes: ByteArray, var pos: Int = 0) {
        fun number(): Long {
            var value = 0L
            for (shift in 0..56 step 7) {
                val b = one()
                value = value or ((b and 127).toLong() shl shift)
                if (b < 128) return value
            }
            if (one() == 0) return value
            invalid()
        }

        fun one(): Int {
            if (pos >= bytes.size) invalid()
            return bytes[pos++].toInt() and 255
        }

        fun bytes(n: Int): ByteArray {
            if (n < 0 || n > bytes.size - pos) invalid()
            return bytes.copyOfRange(pos, pos + n).also { pos += n }
        }

        fun end() = pos == bytes.size
    }

    private fun headerLength(prefix: ByteArray): Int {
        val cursor = Cursor(prefix, 4)
        val body = cursor.number()
        if (cursor.pos !in 5..7 || body !in 2L..(MAX_HEADER - cursor.pos).toLong()) invalid()
        return cursor.pos + body.toInt()
    }

    /** Read only bounded encryption-power metadata from each extra area.
     * LowSpaceRar5 remains the authoritative extra-field grammar validator. */
    private fun payloadCycles(header: ByteArray, extra: Long, nonces: LowSpaceRarHiddenNonces): Int? {
        if (extra !in 0L..header.size.toLong()) invalid()
        val cursor = Cursor(header, header.size - extra.toInt())
        var cycles: Int? = null
        while (!cursor.end()) {
            val n = cursor.number()
            if (n <= 0L || n > header.size - cursor.pos) invalid()
            val end = cursor.pos + n.toInt()
            if (cursor.number() == 1L) {
                if (cycles != null || cursor.number() != 0L) invalid()
                cursor.number() // encryption flags validated by ordinary parser
                cycles = cursor.one()
                kdfRounds(cycles)
                // File salt and IV immediately follow the KDF byte. Record
                // even a different-key payload IV conservatively so the new
                // end record never reuses any observed archive IV.
                if (cursor.pos > end - 32) invalid()
                nonces.observe(header, cursor.pos + 16)
            }
            if (cursor.pos > end) invalid()
            cursor.pos = end
        }
        return cycles
    }

    private fun fields(bytes: ByteArray): Cursor {
        if (bytes.size != headerLength(bytes)) invalid()
        val crc = (0..3).fold(0L) { n, i -> n or ((bytes[i].toLong() and 255) shl (8 * i)) }
        if (CRC32().apply { update(bytes, 4, bytes.size - 4) }.value != crc) invalid("RAR5 header CRC mismatch")
        return Cursor(bytes, 4).also { it.number() }
    }

    /** The archive encryption record itself is necessarily plaintext. */
    fun matches(source: RandomAccessSource): Boolean {
        if (!LowSpaceRar5.matches(source) || source.length < 16L) return false
        return try {
            val head = LowSpaceZipFormat.readBytes(source, 8, minOf(16L, source.length - 8).toInt())
            val cursor = Cursor(head, 4)
            cursor.number()
            cursor.number() == 4L
        } catch (_: LowSpaceException) {
            false
        }
    }

    private data class EncryptionRecord(val raw: ByteArray, val cycles: Int, val salt: ByteArray, val check: ByteArray) {
        fun key(password: ByteArray?): ByteArray {
            if (password == null || password.isEmpty()) {
                throw LowSpaceException(LowSpaceFailure.PASSWORD_REQUIRED, "RAR5 encrypted filenames require a password")
            }
            return RustBridge.lowspaceRar5HeaderKey(salt, check, cycles, password)?.takeIf { it.size == 32 }
                ?: throw LowSpaceException(LowSpaceFailure.WRONG_PASSWORD, "Wrong password or damaged RAR5 password verifier")
        }
    }

    private fun cryptRecord(source: RandomAccessSource): EncryptionRecord {
        val first = LowSpaceZipFormat.readBytes(source, 8, 7)
        val len = headerLength(first)
        if (len > source.length - 8) invalid()
        val raw = LowSpaceZipFormat.readBytes(source, 8, len)
        val h = fields(raw)
        if (h.number() != 4L || h.number() != 0L || h.number() != 0L) unsupported("Unsupported RAR5 header encryption version")
        // Require a real password-check record, not the absent/zero legacy
        // verifier. This destructive route must authenticate the password
        // before inspecting or publishing any member.
        if (h.number() != 1L) unsupported("RAR5 header encryption has no supported password verifier")
        val cycles = h.one()
        if (cycles > 20) unsupported("RAR5 header password work factor exceeds the bounded limit")
        val salt = h.bytes(16)
        val check = h.bytes(12)
        if (check.take(8).all { it == 0.toByte() } || !h.end()) unsupported("Invalid RAR5 header password verifier")
        return EncryptionRecord(raw, cycles, salt, check)
    }

    private fun cipher(mode: Int, key: ByteArray, iv: ByteArray) = Cipher.getInstance("AES/CBC/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
    }

    private data class Decoded(val bytes: ByteArray, val raw: ByteArray)

    private fun readEncrypted(source: RandomAccessSource, offset: Long, key: ByteArray): Decoded {
        if (offset < 0L || offset > source.length - 32L) invalid()
        val first = LowSpaceZipFormat.readBytes(source, offset, 32)
        val iv = first.copyOfRange(0, 16)
        val firstPlain = cipher(Cipher.DECRYPT_MODE, key, iv).doFinal(first, 16, 16)
        try {
            val total = headerLength(firstPlain)
            val padded = (total + 15) and -16
            val disk = 16 + padded
            if (disk > source.length - offset) invalid()
            val raw = ByteArray(disk)
            first.copyInto(raw)
            if (disk > first.size) source.readFully(offset + first.size, raw, first.size, disk - first.size)
            val plaintext = cipher(Cipher.DECRYPT_MODE, key, iv).doFinal(raw, 16, padded)
            try {
                // The length and CRC came from a verified header image.
                val header = plaintext.copyOf(total)
                try {
                    fields(header)
                    return Decoded(header, raw)
                } catch (e: Throwable) {
                    header.fill(0)
                    throw e
                }
            } finally {
                plaintext.fill(0)
            }
        } finally {
            firstPlain.fill(0)
        }
    }

    internal data class Stamp(val offset: Long, val length: Int, val sha: String)

    internal class Proof(private val stamps: List<Stamp>, private val length: Long) {
        fun verify(source: RandomAccessSource, checkCancelled: () -> Unit) {
            if (source.length != length) changed()
            val scratch = ByteArray(MAX_HEADER + 32)
            try {
                for (stamp in stamps) {
                    checkCancelled()
                    if (stamp.offset < 0 || stamp.length > scratch.size || stamp.offset > length - stamp.length) changed()
                    source.readFully(stamp.offset, scratch, 0, stamp.length)
                    if (sha256Digest().apply { update(scratch, 0, stamp.length) }.digest().toHex() != stamp.sha) changed()
                }
            } finally {
                scratch.fill(0)
            }
        }

        fun afterCut(boundary: Long, trailer: ByteArray): Proof {
            val kept = stamps.filter { it.offset <= boundary - it.length }
            return Proof(kept + Stamp(boundary, trailer.size, sha256Hex(trailer)),
                Math.addExact(boundary, trailer.size.toLong()))
        }

        private fun changed(): Nothing =
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Encrypted RAR metadata changed after inspection")
    }

    /** Public cipher framing only. Shared by the member records of one run. */
    internal class Header(
        override val prefix: ByteArray,
        override val originalEnd: ByteArray,
        private val cycles: Int,
        private val salt: ByteArray,
        private val check: ByteArray,
        private val nonces: LowSpaceRarHiddenNonces,
        override val proof: Proof
    ) : RarHiddenHeader {
        /** Empty directory records from our RAR writer may contain an actual
         * encrypted-file password verifier and MAC of the empty payload.
         * Verify that exact decrypted header via the already strict native
         * path; never pass encrypted header bytes to its plain frame parser.
         */
        fun verifyEncryptedDirectory(source: RandomAccessSource, entry: StoredMember, password: ByteArray?): ByteArray {
            if (!entry.isDirectory || !entry.encrypted || entry.size != 0L || entry.dataOffset != entry.memberEndOffset) invalid()
            val key = EncryptionRecord(byteArrayOf(), cycles, salt, check).key(password)
            try {
                val header = readEncrypted(source, entry.memberStartOffset, key)
                try {
                    if (entry.dataOffset != entry.memberStartOffset + header.raw.size) invalid()
                    return RustBridge.lowspaceDecodeRar5(header.bytes, 0, checkNotNull(password))
                        ?.takeIf { it.isEmpty() }
                        ?: throw LowSpaceException(LowSpaceFailure.WRONG_PASSWORD, "RAR5 encrypted directory verifier failed")
                } finally {
                    header.bytes.fill(0)
                }
            } finally {
                key.fill(0)
            }
        }

        override fun trailer(password: ByteArray?, checkCancelled: () -> Unit): ByteArray {
            checkCancelled()
            val key = EncryptionRecord(byteArrayOf(), cycles, salt, check).key(password)
            val padded = ByteArray(16)
            try {
                // The original archive encryption key must stay: retained
                // ciphertext uses that exact salt/KDF. Every new end record
                // uses a fresh random IV and never exposes a plain ENDARC.
                LowSpaceRar5.endHeader.copyInto(padded)
                val iv = nonces.fresh()
                checkCancelled()
                return iv + cipher(Cipher.ENCRYPT_MODE, key, iv).doFinal(padded)
            } finally {
                key.fill(0)
                padded.fill(0)
            }
        }
    }

    internal data class Segment(
        val virtual: Long,
        val physical: Long,
        val plaintext: ByteArray,
        val diskSize: Int,
        val packed: Long
    ) {
        val virtualData get() = virtual + plaintext.size
        val virtualEnd get() = virtualData + packed
        val physicalData get() = physical + diskSize
        val physicalEnd get() = physicalData + packed
    }

    /**
     * A virtual standard archive over bounded plaintext header images and the
     * pinned source's original payload spans. Its offset mapping is exact;
     * readers never retain a second copy of any file payload.
     */
    internal class Projection(
        private val source: RandomAccessSource,
        private val signature: ByteArray,
        private val segments: List<Segment>,
        override val length: Long
    ) : RandomAccessSource {
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            require(offset >= 0 && count >= 0 && offset <= length - count)
            var at = offset
            var out = dstOffset
            var left = count
            if (at < signature.size && left > 0) {
                val n = minOf(left, signature.size - at.toInt())
                signature.copyInto(buffer, out, at.toInt(), at.toInt() + n)
                at += n
                out += n
                left -= n
            }
            while (left > 0) {
                val found = segments.binarySearchBy(at) { it.virtual }
                val index = if (found >= 0) found else -found - 2
                val segment = segments.getOrNull(index) ?: invalid()
                if (at >= segment.virtualEnd) invalid()
                val n = if (at < segment.virtualData) {
                    minOf(left.toLong(), segment.virtualData - at).toInt().also {
                        val start = (at - segment.virtual).toInt()
                        segment.plaintext.copyInto(buffer, out, start, start + it)
                    }
                } else {
                    minOf(left.toLong(), segment.virtualEnd - at).toInt().also {
                        source.readFully(segment.physicalData + at - segment.virtualData, buffer, out, it)
                    }
                }
                at += n
                out += n
                left -= n
            }
        }
        override fun close() = Unit
    }

    fun parse(source: RandomAccessSource, limits: LowSpaceLimits, structureLimit: Long, allowEmpty: Boolean,
              password: ByteArray?, checkCancelled: () -> Unit = {}): StoredArchive {
        if (!matches(source)) invalid()
        val crypt = cryptRecord(source)
        val key = crypt.key(password)
        val stamps = ArrayList<Stamp>()
        val segments = ArrayList<Segment>()
        val payloadWork = HashMap<Long, Int>()
        val nonces = LowSpaceRarHiddenNonces(16)
        val structure = LowSpaceRarFormat.StructureHash(structureLimit)
        val sourceSize = source.length
        val prefix = signature + crypt.raw
        stamps += Stamp(0, prefix.size, sha256Hex(prefix))
        structure.add(0, prefix)
        var physical = prefix.size.toLong()
        var virtual = signature.size.toLong()
        var metadataBytes = prefix.size.toLong()
        val metadataBudget = (Runtime.getRuntime().maxMemory() / 128L).coerceIn(1024 * 1024L, 4 * 1024 * 1024L)
        var work = 0L
        var physicalPrefix: ByteArray? = null
        var encryptedEnd: ByteArray? = null
        var sawFile = false
        var services = 0
        var sawComment = false
        var encryptedCommentEnd: Long? = null
        var encryptedCommentCycles: Int? = null
        try {
            while (true) {
                checkCancelled()
                val decoded = readEncrypted(source, physical, key)
                var retained = false
                try {
                    if (decoded.raw.size.toLong() > metadataBudget - metadataBytes ||
                        segments.size >= MAX_HEADERS) unsupported("Encrypted RAR5 header metadata exceeds its bounded budget")
                    metadataBytes += decoded.raw.size
                    nonces.observe(decoded.raw)
                    val h = fields(decoded.bytes)
                    val type = h.number()
                    val flags = h.number()
                    val extra = if (flags and 1L != 0L) h.number() else 0L
                    val packed = if (flags and 2L != 0L) h.number() else 0L
                    if (packed > sourceSize - physical - decoded.raw.size) invalid()
                    val segment = Segment(virtual, physical, decoded.bytes, decoded.raw.size, packed)
                    var project = true
                    when (type) {
                        1L -> {
                            if (segments.isNotEmpty() || packed != 0L) invalid()
                            physicalPrefix = prefix + decoded.raw
                        }
                        2L -> {
                            if (segments.isEmpty() || encryptedEnd != null) invalid()
                            sawFile = true
                            // Account for worst-case one-member intact-prefix
                            // history commitment per cut, regardless of batching.
                            if (physical > LowSpaceRarFormat.MAX_REPLAY_BYTES || physical > MAX_PREFIX_WORK - work) {
                                unsupported("Encrypted RAR5 retained prefix proof exceeds its bounded work limit")
                            }
                            work += physical
                            payloadCycles(decoded.bytes, extra, nonces)?.let { payloadWork[virtual] = it }
                        }
                        3L -> {
                            // The ordinary parser still validates plain RARS
                            // and CMT services. Independently validate a
                            // canonical encrypted CMT without placing its
                            // decrypted payload in the projection at all.
                            if (segments.isEmpty() || sawFile || ++services > 2 || packed !in 1L..65536L) {
                                unsupported("Encrypted RAR5 auxiliary/quick-open/recovery records are not supported")
                            }
                            val service = LowSpaceRarHiddenMetadata.rar5(decoded.bytes, packed)
                            if (service.isComment) {
                                if (sawComment) invalid("Duplicate RAR5 archive comment")
                                sawComment = true
                            }
                            val payload = LowSpaceZipFormat.readBytes(source, segment.physicalData, packed.toInt())
                            try {
                                service.encrypted?.let { comment ->
                                    checkCancelled()
                                    comment.nonce?.let { nonces.observe(it) }
                                    comment.verify(payload, password)
                                    encryptedCommentEnd = segment.physicalEnd
                                    encryptedCommentCycles = comment.cycles
                                    project = false
                                }
                                stamps += Stamp(segment.physicalData, payload.size, sha256Hex(payload))
                                structure.add(segment.physicalData, payload)
                            } finally {
                                payload.fill(0)
                            }
                        }
                        5L -> {
                            if (segments.isEmpty() || packed != 0L || segment.physicalEnd != sourceSize) invalid()
                            encryptedEnd = decoded.raw
                        }
                        else -> unsupported("Encrypted RAR5 auxiliary/quick-open/recovery records are not supported")
                    }
                    stamps += Stamp(physical, decoded.raw.size, sha256Hex(decoded.raw))
                    structure.add(physical, decoded.raw)
                    if (project) {
                        segments += segment
                        retained = true
                        virtual = segment.virtualEnd
                    }
                    physical = segment.physicalEnd
                    if (type == 5L) break
                } finally {
                    if (!retained) decoded.bytes.fill(0)
                }
            }
            // Parse *all* plaintext framing using the existing strict reader.
            // Among other checks this rejects split volumes, unsupported
            // main locators, services, paths, and unsafe solid dictionaries.
            val projected = Projection(source, signature, segments, virtual)
            val validated = LowSpaceRar5.parse(projected, limits, structureLimit, allowEmpty)
            if (validated.rarQuickOpen != null || validated.rarRecovery != null) {
                unsupported("Encrypted RAR5 active auxiliary locators are not supported")
            }
            // Bound payload/replay work before any output. Directory MAC
            // verifiers require their own independent password derivation.
            val directoryKdfWork = validated.entries.filter { it.isDirectory && it.encrypted }.sumOf {
                4L * kdfRounds(payloadWork[it.memberStartOffset] ?: invalid())
            }
            // A preserved encrypted comment may be authenticated again on
            // every projected/recovery parse, even with very few data bytes.
            val commentKdfWork = encryptedCommentCycles?.let { 4L * (validated.entries.size + 2L) * kdfRounds(it) } ?: 0L
            enforceKdfBudget(crypt.cycles, validated.entries.filterNot { it.isDirectory }.map {
                it.rarReplayIndex to payloadWork[it.memberStartOffset]
            }, validated.entries.size, maxWork = MAX_KDF_WORK - directoryKdfWork - commentKdfWork)
            // Map the visible parser's metadata-only remainder boundary;
            // creator markers may be discarded, real user comments may not.
            val mainEnd = maxOf(encryptedCommentEnd ?: 0L,
                segments.singleOrNull { it.virtualEnd == validated.rarEmptyBoundary }?.physicalEnd ?: invalid())
            val hidden = Header(checkNotNull(physicalPrefix), checkNotNull(encryptedEnd), crypt.cycles,
                crypt.salt, crypt.check, nonces, Proof(stamps, sourceSize))
            fun segmentAt(offset: Long): Segment =
                segments.binarySearchBy(offset) { it.virtual }.takeIf { it >= 0 }?.let { segments[it] } ?: invalid()
            val mapped = validated.entries.map { entry ->
                val segment = segmentAt(entry.memberStartOffset)
                if (entry.dataOffset != segment.virtualData || entry.memberEndOffset != segment.virtualEnd) invalid()
                val replay = if (entry.rarReplayIndex >= 0) segmentAt(entry.rarReplayStart).physical else -1L
                entry.copy(memberStartOffset = segment.physical, dataOffset = segment.physicalData,
                    memberEndOffset = segment.physicalEnd, rar5Encoded = !entry.isDirectory || entry.encrypted,
                    rarReplayStart = replay, rarHidden = hidden)
            }
            checkCancelled()
            return StoredArchive(mapped, sourceSize, rar5 = true, rarStructureSha = structure.finish(),
                rarEmptyBoundary = mainEnd, rarUserMetadata = validated.rarUserMetadata || encryptedCommentEnd != null, rarHidden = hidden)
        } finally {
            key.fill(0)
            segments.forEach { it.plaintext.fill(0) }
        }
    }
}
