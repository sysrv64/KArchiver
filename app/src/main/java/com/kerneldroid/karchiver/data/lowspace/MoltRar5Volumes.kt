package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

/** One original on-disk data fragment. Nonfinal split fragments carry their
 * own packed CRC32 or BLAKE2sp; the final record carries the whole-file checksum. */
internal data class RarStoredFragment(val offset: Long, val length: Long, val packedCrc: Long?,
                                      val packedHash: ByteArray? = null)

/** Strict visible, non-solid RAR5 native-volume profile.
 * Unlike raw split ZIP/7z, each physical volume has its own signature, main
 * header and terminal record. Logical file parts are joined only after exact
 * ordinal/header/metadata consistency checks; no synthetic archive is written. */
internal object MoltRar5Volumes {
    private val signature = byteArrayOf(82, 97, 114, 33, 26, 7, 1, 0)
    private const val MAX_HEADER = 65536
    private const val MAX_FRAGMENTS = 65536
    private const val IO_BYTES = 64 * 1024
    private const val MAX_DICTIONARY = 64L * 1024 * 1024
    private const val EMPTY_BLAKE2SP = "dd0e891776933f43c7d032b08a917e25741f8aa9a12c12e1cac8801500f2ca4f"
    // Vendor native volumes require the common skip-unknown flag on ENDARC,
    // with the next-volume bit cleared. The ordinary single-file marker with
    // common flags zero is rejected by independent stock volume readers.
    val endHeader get() = byteArrayOf(29, 119, 86, 81, 3, 5, 4, 0)

    private fun invalid(detail: String): Nothing = throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, detail)
    private fun unsupported(detail: String): Nothing = throw LowSpaceException(LowSpaceFailure.MULTI_VOLUME, detail)

    private class Cursor(val bytes: ByteArray, var pos: Int = 0) {
        fun one(): Int {
            if (pos >= bytes.size) invalid("Truncated RAR5 volume header")
            return bytes[pos++].toInt() and 255
        }
        fun number(): Long {
            var result = 0L
            for (shift in 0..56 step 7) {
                val byte = one()
                result = result or ((byte and 127).toLong() shl shift)
                if (byte < 128) return result
            }
            if (one() == 0) return result
            invalid("RAR5 volume number exceeds signed bounds")
        }
        fun small(): Int = number().takeIf { it <= Int.MAX_VALUE }?.toInt()
            ?: invalid("RAR5 volume field is too large")
        fun take(length: Int): ByteArray {
            if (length < 0 || length > bytes.size - pos) invalid("Truncated RAR5 volume field")
            return bytes.copyOfRange(pos, pos + length).also { pos += length }
        }
        fun word(): Long = take(4).foldRight(0L) { b, n -> (n shl 8) or (b.toLong() and 255) }
        fun quad(): Long = take(8).foldRight(0L) { b, n -> (n shl 8) or (b.toLong() and 255) }
        fun done() = pos == bytes.size
    }

    private data class Block(val raw: ByteArray, val fields: Cursor, val kind: Int, val flags: Int,
                             val extra: Int, val packed: Long, val data: Long, val end: Long)

    private fun header(source: RandomAccessSource, at: Long, volumeEnd: Long): Block {
        if (at < 0 || volumeEnd - at < 7L) invalid("Truncated RAR5 volume header")
        val probe = Cursor(LowSpaceZipFormat.readBytes(source, at, 7), 4)
        val size = probe.small()
        if (probe.pos - 4 > 3 || size !in 2..MAX_HEADER - probe.pos || probe.pos + size > volumeEnd - at) {
            invalid("Invalid RAR5 volume header extent")
        }
        val raw = LowSpaceZipFormat.readBytes(source, at, probe.pos + size)
        val h = Cursor(raw)
        if (h.word() != CRC32().apply { update(raw, 4, raw.size - 4) }.value || h.small() != size) {
            invalid("RAR5 volume header CRC mismatch")
        }
        val kind = h.small()
        val flags = h.small()
        val extra = if (flags and 1 != 0) h.small() else 0
        val packed = if (flags and 2 != 0) h.number() else 0L
        val data = at + raw.size
        if (packed > volumeEnd - data || extra > raw.size - h.pos) invalid("RAR5 fragment crosses a physical volume boundary")
        return Block(raw, h, kind, flags, extra, packed, data, data + packed)
    }

    private fun validateMain(block: Block, ordinal: Int) {
        if (block.kind != 1 || block.flags !in listOf(0, 1, 4, 5) || block.packed != 0L) {
            unsupported("RAR5 volume must begin with an ordinary visible main header")
        }
        val h = block.fields
        val flags = h.small()
        if (flags != (if (ordinal == 0) 1 else 3)) unsupported("Only non-solid RAR5 volumes without recovery/lock flags are supported")
        if (ordinal != 0 && h.small() != ordinal) invalid("RAR5 volume number is inconsistent")
        if (block.extra != h.bytes.size - h.pos) invalid("Invalid RAR5 volume main metadata")
        var locator = false
        while (!h.done()) {
            val field = Cursor(h.take(h.small()))
            // Standard vendor writers may reserve a zero QO/RR locator. An
            // active locator or unrelated archive metadata needs ordinary extraction.
            if (locator || field.small() != 1) unsupported("Unsupported RAR5 volume main extra field")
            locator = true
            val found = field.small()
            if (found !in 0..3) unsupported("Unknown RAR5 volume locator flags")
            if (found and 1 != 0 && field.number() != 0L) unsupported("Active RAR5 volume quick-open cache")
            if (found and 2 != 0 && field.number() != 0L) unsupported("Active RAR5 volume recovery record")
            if (!field.done()) invalid("Trailing RAR5 volume locator metadata")
        }
    }

    private fun timestamp(field: Cursor): MoltFileTimes.Rar5TimeHint {
        val flags = field.small()
        if (flags and 31 != flags || flags and 16 != 0 && flags and 1 == 0) unsupported("Unsupported RAR5 volume time flags")
        val count = Integer.bitCount(flags and 14)
        val unix = flags and 1 != 0
        val values = LongArray(count) { if (unix) field.word() else field.quad() }
        val nanos = if (flags and 16 != 0) LongArray(count) {
            field.word().also { if (it >= 1_000_000_000L) invalid("Invalid RAR5 volume timestamp") }
        } else null
        if (!field.done()) invalid("Trailing RAR5 volume timestamp")
        if (flags and 2 == 0) return MoltFileTimes.Rar5TimeHint()
        return MoltFileTimes.Rar5TimeHint(true, if (unix) MoltFileTimes.rar5UnixMillis(values[0], nanos?.get(0) ?: 0L)
        else MoltFileTimes.fileTimeMillis(values[0]))
    }

    private data class FileRecord(val path: String, val directory: Boolean, val size: Long, val crc: Long?,
                                  val metadataSha: String, val modifiedMillis: Long?, val method: Int,
                                  val blake2sp: ByteArray?, val encryptionPower: Int?, val extraSize: Int, val headerBeforeCrc: ByteArray, val headerAfterCrc: ByteArray)

    private fun file(block: Block): FileRecord {
        if (block.kind != 2 || block.flags and (1 or 2 or 8 or 16).inv() != 0) {
            unsupported("Unsupported RAR5 volume file/service header")
        }
        val h = block.fields
        val start = h.pos
        val flags = h.small()
        if (flags !in 0..7) unsupported("Unknown-size RAR5 volume member")
        val directory = flags and 1 != 0
        val size = h.number()
        val attrs = h.small()
        val baseTime = if (flags and 2 != 0) h.word() else null
        val crcAt = h.pos
        val crc = if (flags and 4 != 0) h.word() else null
        val crcEnd = h.pos
        val compression = h.small()
        val version = compression and 63
        val method = (compression ushr 7) and 7
        if (version > 1 || compression and 64 != 0 || method > 5 ||
            (version == 0 && compression ushr 14 != 0) || compression ushr 21 != 0
        ) unsupported("Unsupported or solid RAR5 volume codec")
        if (method != 0) {
            val power = (compression ushr 10) and 31
            val fraction = (compression ushr 15) and 31
            val dictionary = (32L + fraction) shl (power + 12)
            if (dictionary > MAX_DICTIONARY) unsupported("RAR5 volume dictionary exceeds the bounded decoder limit")
        }
        val host = h.small()
        when (host) {
            0 -> if (attrs and 0x408 != 0 || ((attrs and 0x10) != 0) != directory) unsupported("Unsafe RAR5 volume attribute")
            1 -> if (attrs and 0xf000 != (if (directory) 0x4000 else 0x8000)) unsupported("RAR5 volume member must be a regular file or directory")
            else -> unsupported("Unknown RAR5 volume host")
        }
        val nameLength = h.small()
        if (nameLength > 4095) unsupported("RAR5 volume path exceeds 4095 UTF-8 bytes")
        val name = try { h.take(nameLength).decodeToString(throwOnInvalidSequence = true) }
        catch (_: java.nio.charset.CharacterCodingException) { invalid("Invalid RAR5 volume path encoding") }
        if ((host == 1 && '\\' in name) || '\ufffe' in name || (!directory && (name.endsWith('/') || name.endsWith('\\')))) {
            invalid("Unsafe or ambiguous RAR5 volume name")
        }
        val path = LowSpaceZipFormat.sanitizeRelativePath(name, directory)
            ?: throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Unsafe RAR5 volume member path")
        if (path.toByteArray(Charsets.UTF_8).size > 4095) unsupported("RAR5 volume output path exceeds 4095 UTF-8 bytes")
        if (block.extra != h.bytes.size - h.pos) invalid("RAR5 volume extra area extent mismatch")
        var timestamps = false
        var extraTime = MoltFileTimes.Rar5TimeHint()
        var hash: ByteArray? = null
        var hashBegin = block.raw.size
        var encryptionPower: Int? = null
        var cryptFlagsAt = -1
        while (!h.done()) {
            val fieldLength = h.small()
            val fieldStart = h.pos
            val field = Cursor(h.take(fieldLength))
            when (field.small()) {
                1 -> {
                    // Visible-header RAR5 volume encryption uses one CBC
                    // stream across the joined physical fragments. A
                    // nonfinal record has plain packed CRC; the final
                    // record has the keyed checksum flag. Keep all other
                    // salt/IV/password-verifier bytes exactly identical.
                    if (encryptionPower != null || field.number() != 0L) unsupported("Unsupported RAR5 volume encryption")
                    cryptFlagsAt = fieldStart + field.pos
                    val cryptFlags = field.one()
                    val expected = if (block.flags and 16 != 0) 1 else 3
                    if (cryptFlags != expected) unsupported("RAR5 volume encryption requires verified checksum framing")
                    val power = field.one()
                    if (power !in 0..20 || field.bytes.size - field.pos != 44) unsupported("Invalid RAR5 volume password verifier")
                    field.take(32) // exact original salt and IV (bound by metadata proof)
                    val check = field.take(8)
                    val checkSha = field.take(4)
                    if (!sha256Digest().digest(check).copyOf(4).contentEquals(checkSha)) {
                        invalid("RAR5 volume password verifier checksum mismatch")
                    }
                    if (size == 0L && check.all { it == 0.toByte() }) {
                        unsupported("Empty encrypted RAR5 volume has no usable password verifier")
                    }
                    encryptionPower = power
                }
                2 -> {
                    if (hash != null || field.number() != 0L || field.bytes.size - field.pos != 32) {
                        unsupported("Unsupported RAR5 volume hash record")
                    }
                    hashBegin = fieldStart + field.pos
                    hash = field.take(32)
                }
                3 -> {
                    if (timestamps) invalid("Duplicate RAR5 volume timestamp")
                    timestamps = true
                    extraTime = timestamp(field)
                }
                else -> unsupported("Linked or auxiliary RAR5 volume members are unsupported")
            }
        }
        if (encryptionPower != null) {
            if (directory) unsupported("Encrypted native RAR5 directories remain unsupported")
            // Actual stock visible encrypted empty records are independent
            // and never split: Store has no ciphertext, and -m3 has exactly
            // one encrypted block. The complete nonzero password verifier
            // and keyed checksum flag were required above. Both the empty
            // logical result and its credential still go through native EOF.
            if (size == 0L && (block.flags and 24 != 0 ||
                    !((method == 0 && block.packed == 0L) || (method == 3 && block.packed == 16L))
                )
            ) unsupported("Unsupported empty encrypted RAR5 volume geometry")
        }
        if (directory) {
            if (block.flags and 24 != 0 || size != 0L || block.packed != 0L || method != 0 ||
                (crc != null && crc != 0L) || (hash != null && hash.toHex() != EMPTY_BLAKE2SP)
            ) invalid("Invalid split RAR5 directory")
        } else {
            // Vendor -htb stores BLAKE2sp instead of CRC. Keep the original
            // strict CRC profile, and admit exactly one recognized checksum.
            if ((crc == null) == (hash == null)) unsupported("RAR5 volume fragments require one recognized checksum")
            if ((method != 0 || hash != null || encryptionPower != null) && !RustBridge.isLoaded()) unsupported("Native RAR5 decoder unavailable")
        }
        // Split fragments carry the same member fields except their packed
        // length and checksum value (CRC32 or BLAKE2sp).
        val proof = sha256Digest().apply {
            update(block.raw, start, crcAt - start)
            if (encryptionPower != null) {
                // Stock encrypted -htb records use the same encryption
                // flag transition as CRC records. The nonfinal BLAKE2sp
                // field authenticates ciphertext, while the final hash is
                // keyed. Normalize only that flag and the differing hash
                // value; retain exact salt/IV, verifier, and field framing.
                val tail = block.raw.copyOfRange(crcEnd, block.raw.size)
                tail[cryptFlagsAt - crcEnd] = 1
                if (hash != null) tail.fill(0, hashBegin - crcEnd, hashBegin - crcEnd + hash.size)
                update(tail)
            } else {
                update(block.raw, crcEnd, hashBegin - crcEnd)
                val hashEnd = hashBegin + (hash?.size ?: 0)
                update(block.raw, hashEnd, block.raw.size - hashEnd)
            }
        }.digest().toHex()
        val native = !directory && (method != 0 || hash != null || encryptionPower != null)
        return FileRecord(path, directory, size, crc, proof,
            if (directory) null else MoltFileTimes.rar5ModifiedMillis(baseTime, extraTime), method, hash, encryptionPower, block.extra,
            if (native) block.raw.copyOfRange(start, crcAt) else byteArrayOf(),
            if (native) block.raw.copyOfRange(crcEnd, block.raw.size) else byteArrayOf())
    }

    private data class Pending(val record: FileRecord, val start: Long, val parts: MutableList<RarStoredFragment>,
                               var packed: Long = 0L)

    private fun vint(value: Long): ByteArray {
        require(value >= 0L)
        var rest = value
        val out = ByteArrayOutputStream(10)
        while (rest >= 128L) {
            out.write((rest and 127).toInt() or 128)
            rest = rest ushr 7
        }
        out.write(rest.toInt())
        return out.toByteArray()
    }

    private fun leWord(value: Long): ByteArray = ByteArray(4) { (value ushr (8 * it)).toByte() }

    /** The ordinary native independent-member decoder receives one virtual
     * header, exactly the validated final file fields, and the original joined
     * packed span. Only common split flags and total packed extent are
     * normalized. This header never enters the source archive or recovery WAL. */
    private fun normalizedHeader(record: FileRecord, packed: Long): ByteArray {
        val body = ByteArrayOutputStream().apply {
            write(vint(2))
            write(vint(if (record.extraSize == 0) 2 else 3))
            if (record.extraSize != 0) write(vint(record.extraSize.toLong()))
            write(vint(packed))
            write(record.headerBeforeCrc)
            record.crc?.let { write(leWord(it)) }
            write(record.headerAfterCrc)
        }.toByteArray()
        val hashed = vint(body.size.toLong()) + body
        if (hashed.size + 4 > MAX_HEADER) unsupported("Normalized RAR5 volume file header exceeds limit")
        return leWord(CRC32().apply { update(hashed) }.value) + hashed
    }

    fun parse(source: RandomAccessSource, capacity: Long, limits: LowSpaceLimits,
              allowEmpty: Boolean = false): StoredArchive {
        if (capacity <= 0L || source.length <= 0L) invalid("Invalid RAR5 volume set size")
        val count = (source.length - 1) / capacity + 1
        if (count !in 1L..MoltSplitArchiveAccess.MAX_PARTS.toLong()) unsupported("RAR5 volume count exceeds limit")
        val entries = ArrayList<StoredMember>()
        val names = HashSet<String>()
        val structure = LowSpaceRarFormat.StructureHash(LowSpaceRarFormat.MAX_REPLAY_BYTES)
        val buffer = ByteArray(IO_BYTES)
        val metadataBudget = minOf(32L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 8L)
        var metadataBytes = 0L
        var retainedHeap = 0L
        var fragments = 0
        var total = 0L
        var pending: Pending? = null
        var firstMainEnd = 0L
        val passwordWork = MoltRarPasswordWork.rar5(false)
        for (ordinal in 0 until count.toInt()) {
            val volumeStart = ordinal * capacity
            val volumeEnd = volumeStart + minOf(capacity, source.length - volumeStart)
            if (volumeEnd - volumeStart < signature.size ||
                !LowSpaceZipFormat.readBytes(source, volumeStart, signature.size).contentEquals(signature)
            ) invalid("Missing physical RAR5 volume signature")
            structure.add(volumeStart, signature)
            val main = header(source, volumeStart + signature.size, volumeEnd)
            validateMain(main, ordinal)
            metadataBytes = Math.addExact(metadataBytes, main.raw.size.toLong())
            if (metadataBytes > metadataBudget) unsupported("RAR5 volume index exceeds safe bounds")
            structure.add(volumeStart + signature.size, main.raw)
            if (ordinal == 0) firstMainEnd = main.end
            var at = main.end
            var first = true
            var splitAfterSeen = false
            while (true) {
                val block = header(source, at, volumeEnd)
                metadataBytes = Math.addExact(metadataBytes, block.raw.size.toLong())
                if (metadataBytes > metadataBudget || ++fragments > MAX_FRAGMENTS) unsupported("RAR5 volume index exceeds safe bounds")
                structure.add(at, block.raw)
                if (block.kind == 5) {
                    if (block.flags != 4 || block.packed != 0L || block.extra != 0 ||
                        block.fields.small() != (if (ordinal.toLong() + 1 == count) 0 else 1) || !block.fields.done()
                    ) invalid("RAR5 volume terminal marker is inconsistent")
                    if (first && (pending != null || ordinal.toLong() + 1 != count)) invalid("RAR5 set contains an empty nonterminal volume")
                    if (ordinal.toLong() + 1 == count && pending != null) invalid("Missing final RAR5 split fragment")
                    // Vendor volumes pad the preceding physical part after its
                    // continuation marker. Nonzero data there is not disposable.
                    if (volumeEnd - block.end > 1024 * 1024L) unsupported("RAR5 volume padding exceeds bounded profile")
                    var pad = block.end
                    while (pad < volumeEnd) {
                        val n = minOf(buffer.size.toLong(), volumeEnd - pad).toInt()
                        source.readFully(pad, buffer, 0, n)
                        for (i in 0 until n) if (buffer[i] != 0.toByte()) unsupported("Unknown bytes after RAR5 volume ENDARC")
                        pad += n
                    }
                    break
                }
                if (splitAfterSeen) invalid("Split-after fragment must be terminal in its volume")
                val record = file(block)
                val before = block.flags and 8 != 0
                val after = block.flags and 16 != 0
                val member = if (before) {
                    if (!first) invalid("RAR5 split-before member is not first in its volume")
                    val prior = pending ?: invalid("RAR5 split-before fragment has no preceding member")
                    if (prior.record.metadataSha != record.metadataSha) invalid("RAR5 split fragments disagree about member metadata")
                    prior
                } else {
                    if (pending != null) invalid("Missing RAR5 split-before fragment")
                    Pending(record, at, ArrayList())
                }
                if (block.packed > source.length - member.packed ||
                    (record.method == 0 && record.encryptionPower == null && block.packed > record.size - member.packed)
                ) invalid("RAR5 packed fragment exceeds its bounded geometry")
                member.packed += block.packed
                member.parts += RarStoredFragment(block.data, block.packed, if (after) record.crc else null,
                    if (after) record.blake2sp else null)
                if (after) {
                    splitAfterSeen = true
                    pending = member
                } else {
                    if (record.encryptionPower != null) {
                        val empty = record.size == 0L
                        if ((!empty && member.packed <= 0L) || member.packed % 16L != 0L ||
                            (record.method == 0 && (member.packed < record.size || member.packed - record.size > 15L))
                        ) invalid("Invalid native RAR5 encrypted packed extent")
                        passwordWork.member(false, false, MoltRarPasswordWork.rar5Rounds(record.encryptionPower))
                    } else if (record.method == 0 && member.packed != record.size) {
                        invalid("RAR5 stored fragment lengths do not match member size")
                    }
                    if (record.method != 0 && (member.packed <= 0L ||
                            (record.size <= 0L && record.encryptionPower == null))
                    ) invalid("Empty compressed RAR5 volume member")
                    if (entries.size >= limits.maxEntries || record.size > limits.maxEntryBytes || record.size > limits.maxTotalBytes - total) {
                        throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "RAR5 volume set exceeds extraction limits")
                    }
                    if (!record.directory) LowSpaceZipFormat.checkCompressionRatio(record.path, member.packed, record.size, limits)
                    val key = LowSpaceZipFormat.collisionKey(record.path)
                    if (!names.add(key)) {
                        throw LowSpaceException(LowSpaceFailure.DUPLICATE_PATH, "Duplicate RAR5 volume member path")
                    }
                    val normalized = if (!record.directory && (record.method != 0 || record.blake2sp != null || record.encryptionPower != null))
                        normalizedHeader(record, member.packed) else null
                    // OutputPreflight retains an ancestor-key set. Charge
                    // the worst-case distinct prefix allocations before any
                    // later path traversal or output creation.
                    var ancestors = 0L
                    for (index in key.indices) if (key[index] == '/') {
                        ancestors = Math.addExact(ancestors, 128L + index * 2L)
                    }
                    retainedHeap = Math.addExact(retainedHeap,
                        512L + record.path.length * 8L + key.length * 4L + ancestors +
                            member.parts.size * 112L + (normalized?.size ?: 0))
                    if (retainedHeap > metadataBudget) unsupported("RAR5 indexed volume members exceed heap budget")
                    entries += StoredMember(record.path, record.directory, member.start, member.parts.first().offset,
                        record.size, block.end, if (record.encryptionPower != null) null else record.crc,
                        rar5Encoded = normalized != null, encrypted = record.encryptionPower != null, modifiedMillis = record.modifiedMillis,
                        rarStoredParts = if (record.directory) null else member.parts.toList(), rarVolumeCompressedHeader = normalized)
                    total += record.size
                    pending = null
                }
                first = false
                at = block.end
            }
        }
        if (entries.isEmpty() && !allowEmpty) throw LowSpaceException(LowSpaceFailure.EMPTY, "Empty RAR5 volume set")
        LowSpaceZipFormat.requireConsistentOutputPaths(entries.asSequence().map { it.relativePath to it.isDirectory })
        return StoredArchive(entries, source.length, rar5 = true, rarStructureSha = structure.finish(),
            rarEmptyBoundary = firstMainEnd, rarVolumeSet = true)
    }

    /** The first omitted logical file starts at its earliest original
     * fragment, never in an already-retained member's continuation. */
    fun verifyCutTopology(source: RandomAccessSource, capacity: Long, boundary: Long, remaining: Int,
                          outputs: List<CutOutput>, limits: LowSpaceLimits, verifyPayloads: Boolean = false,
                          password: ByteArray? = null, checkCancelled: () -> Unit = {}) {
        val layout = parse(source, capacity, limits)
        if (remaining !in 0 until layout.entries.size ||
            layout.entries[remaining].memberStartOffset != boundary ||
            (remaining == 0 && boundary != layout.rarEmptyBoundary)
        ) invalid("RAR5 volume cut does not start at an omitted member boundary")
        val removed = layout.entries.subList(remaining, layout.entries.size)
        val expected = LinkedHashMap<String, StoredMember>()
        for (entry in removed) {
            checkCancelled()
            if (entry.isDirectory && entry.relativePath.isEmpty()) continue
            if (expected.put(entry.relativePath, entry) != null || expected.size > LowSpaceZipJournal.MAX_ATOMIC_OUTPUTS) {
                throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "RAR5 volume cut exceeds its exact output proof set")
            }
        }
        val recorded = outputs.associateBy { it.relativePath }
        if (outputs.size != recorded.size || expected.keys != recorded.keys ||
            expected.any { (name, entry) ->
                val proof = recorded.getValue(name)
                entry.isDirectory != proof.isDirectory || proof.length != (if (entry.isDirectory) 0L else entry.size)
            }
        ) {
            throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "RAR5 volume output proofs do not cover the omitted logical members")
        }
        if (!verifyPayloads) return
        // Before redoing a reversible old-size cut, authenticate the exact
        // original logical bytes as well as the recorded file names/lengths.
        // A durable but incorrect matching output digest must not authorize
        // retiring an omitted source member. This also verifies compressed
        // and hash-only native fragments through their real decoder.
        val buffer = ByteArray(IO_BYTES)
        try {
            for ((name, entry) in expected) {
                checkCancelled()
                if (entry.isDirectory) continue
                val digest = sha256Digest()
                stream(source, entry, buffer, checkCancelled, digest::update, password)
                if (digest.digest().toHex() != recorded.getValue(name).digest) throw LowSpaceException(
                    LowSpaceFailure.VERIFY_FAILED, "RAR5 volume removed payload does not match its published proof")
            }
            // Visible encryption has no archive-level password check. The
            // remaining encrypted payloads still authenticate the current
            // credential before a reversible old-size redo.
            for (entry in layout.entries.subList(0, remaining)) if (entry.encrypted) {
                checkCancelled()
                stream(source, entry, buffer, checkCancelled, { _, _, _ -> }, password)
            }
        } finally {
            buffer.fill(0)
        }
    }

    /** Once a physical tail has already been shortened, the discarded
     * ciphertext is no longer reconstructable. Authenticate still-retained
     * encrypted members before any remaining physical retirement. */
    fun authenticateRetained(source: RandomAccessSource, capacity: Long, limits: LowSpaceLimits,
                             password: ByteArray?, checkCancelled: () -> Unit): Int {
        val layout = parse(source, capacity, limits)
        val buffer = ByteArray(IO_BYTES)
        try {
            for (entry in layout.entries) if (entry.encrypted) {
                checkCancelled()
                stream(source, entry, buffer, checkCancelled, { _, _, _ -> }, password)
            }
        } finally {
            buffer.fill(0)
        }
        return layout.entries.size
    }

    /** Verify every packed continuation and the logical member checksum
     * while streaming exactly the original physical fragment bytes. */
    fun stream(source: RandomAccessSource, entry: StoredMember, buffer: ByteArray,
               checkCancelled: () -> Unit, consume: (ByteArray, Int, Int) -> Unit, password: ByteArray? = null) {
        if (entry.encrypted && (password == null || password.isEmpty())) {
            throw LowSpaceException(LowSpaceFailure.PASSWORD_REQUIRED, "RAR5 volume requires a password")
        }
        entry.rarVolumeCompressedHeader?.let { header ->
            streamNativeMember(source, entry, header, buffer, checkCancelled, consume, password)
            return
        }
        if (entry.rar5Encoded) invalid("Native RAR5 volume member lacks its decoder header")
        val expected = entry.crc32 ?: invalid("RAR5 volume member has no final CRC")
        val whole = CRC32()
        var total = 0L
        for (part in checkNotNull(entry.rarStoredParts)) {
            val fragment = CRC32()
            var at = 0L
            while (at < part.length) {
                checkCancelled()
                val n = minOf(buffer.size.toLong(), part.length - at).toInt()
                source.readFully(part.offset + at, buffer, 0, n)
                fragment.update(buffer, 0, n)
                whole.update(buffer, 0, n)
                consume(buffer, 0, n)
                at += n
            }
            if (part.packedCrc != null && fragment.value != part.packedCrc) {
                throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "RAR5 split packed CRC mismatch")
            }
            total = Math.addExact(total, part.length)
        }
        if (total != entry.size || whole.value != expected) {
            throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "RAR5 split member CRC mismatch")
        }
    }

    /** Virtual single-member bytes consumed by the existing seekable native
     * RAR decoder. The packed spans remain on their original physical source;
     * even a decoder that seeks backward cannot open or mutate a path. */
    private class JoinedPackedSource(
        private val source: RandomAccessSource, private val header: ByteArray, physical: List<RarStoredFragment>
    ) : RandomAccessSource {
        private val parts = physical.filter { it.length > 0L }
        private val starts = LongArray(parts.size + 1).apply {
            for (index in parts.indices) this[index + 1] = Math.addExact(this[index], parts[index].length)
        }
        override val length = Math.addExact(header.size.toLong(), starts.last())

        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            if (offset < 0L || count < 0 || offset > length - count || dstOffset !in 0..buffer.size - count) {
                invalid("Native RAR5 volume decoder read outside verified member")
            }
            var at = offset
            var dst = dstOffset
            var left = count
            if (left > 0 && at < header.size) {
                val n = minOf(left, header.size - at.toInt())
                header.copyInto(buffer, dst, at.toInt(), at.toInt() + n)
                at += n; dst += n; left -= n
            }
            while (left > 0) {
                val packedAt = at - header.size
                val found = starts.binarySearch(packedAt)
                val index = if (found >= 0) found else -found - 2
                val part = parts.getOrNull(index) ?: invalid("Native RAR5 volume decoder packed offset")
                val within = packedAt - starts[index]
                val n = minOf(left.toLong(), part.length - within).toInt()
                source.readFully(part.offset + within, buffer, dst, n)
                at += n; dst += n; left -= n
            }
        }
        override fun close() = Unit
    }

    /** A nonfinal -htb fragment's BLAKE2sp authenticates its raw packed
     * bytes, not decompressed data. Verify it with the same native bounded
     * Store decoder as an ephemeral, single-record read-only projection.
     * Its input is exactly one original fragment and its sink discards bytes. */
    private fun verifyPackedHash(source: RandomAccessSource, entry: StoredMember, part: RarStoredFragment,
                                 hash: ByteArray, checkCancelled: () -> Unit) {
        if (part.length == 0L) {
            if (hash.toHex() != EMPTY_BLAKE2SP) throw LowSpaceException(
                LowSpaceFailure.VERIFY_FAILED, "RAR5 empty split packed BLAKE2sp mismatch")
            return
        }
        val name = "fragment.bin".toByteArray(Charsets.US_ASCII)
        val hashField = byteArrayOf(2, 0) + hash // hash extra ID, BLAKE2sp algorithm
        val extra = vint(hashField.size.toLong()) + hashField
        val body = ByteArrayOutputStream().apply {
            write(vint(2)); write(vint(3)) // file; extra and packed size
            write(vint(extra.size.toLong())); write(vint(part.length))
            write(vint(0)); write(vint(part.length)) // no CRC; raw Store length
            write(vint(0x81a4)); write(vint(0)); write(vint(1)) // regular, Store, Unix
            write(vint(name.size.toLong())); write(name); write(extra)
        }.toByteArray()
        val hashed = vint(body.size.toLong()) + body
        val header = leWord(CRC32().apply { update(hashed) }.value) + hashed
        val virtual = JoinedPackedSource(source, header, listOf(part))
        val normalized = entry.copy(memberStartOffset = 0L, dataOffset = header.size.toLong(),
            memberEndOffset = virtual.length, size = part.length, crc32 = null,
            rar5Encoded = true, encrypted = false, rarStoredParts = null, rarVolumeCompressedHeader = null)
        try {
            // The projected Store record verifies the actual packed bytes,
            // including ciphertext. It deliberately has no encryption
            // metadata; only the complete logical record uses the password.
            LowSpaceRarFormat.streamSeekable(virtual, normalized, null, checkCancelled) { _, _, _ -> }
        } catch (e: LowSpaceException) {
            if (e.failure != LowSpaceFailure.VERIFY_FAILED) throw e
            throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "RAR5 split packed BLAKE2sp mismatch", e)
        }
    }

    private fun streamNativeMember(source: RandomAccessSource, entry: StoredMember, header: ByteArray, buffer: ByteArray,
                                 checkCancelled: () -> Unit, consume: (ByteArray, Int, Int) -> Unit, password: ByteArray?) {
        val physical = checkNotNull(entry.rarStoredParts)
        // Nonfinal native split records carry a packed checksum, not the
        // whole-file checksum. Verify those actual packed bytes independently before
        // letting the decoder seek or produce any output for the member.
        for (part in physical) {
            checkCancelled()
            part.packedHash?.let { hash -> verifyPackedHash(source, entry, part, hash, checkCancelled) }
            val expected = part.packedCrc ?: continue
            val crc = CRC32()
            var at = 0L
            while (at < part.length) {
                checkCancelled()
                val n = minOf(buffer.size.toLong(), part.length - at).toInt()
                source.readFully(part.offset + at, buffer, 0, n)
                crc.update(buffer, 0, n)
                at += n
            }
            if (crc.value != expected) throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "RAR5 split packed CRC mismatch")
        }
        val virtual = JoinedPackedSource(source, header, physical)
        val normalized = entry.copy(memberStartOffset = 0L, dataOffset = header.size.toLong(),
            memberEndOffset = virtual.length, rar5Encoded = true, rarStoredParts = null, rarVolumeCompressedHeader = null)
        // Existing native reader verifies exact packed extent, output size
        // and both recognized checksum types before returning success. No temporary archive.
        LowSpaceRarFormat.streamSeekable(virtual, normalized, password, checkCancelled, consume)
    }
}
