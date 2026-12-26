package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import java.util.zip.CRC32

/** Strict legacy RAR3/4 encrypted-header framing. The visible RAR parser
 * validates a temporary plaintext projection; the actual retained member
 * headers and payload ciphertext are never rewritten or persisted in plain. */
internal object LowSpaceRar4Hidden {
    private val marker = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1a, 7, 0)
    private const val MAIN_SIZE = 13
    private const val PREFIX = 20L
    private const val MAX_PREFIX_WORK = 8L * 1024 * 1024 * 1024
    // RAR3's fixed 2^18 SHA1 derivation is substantially more expensive than
    // an ordinary header parse. Bound worst-case per-member replay + repeated
    // retained-index reparses before any output can be admitted.
    private const val MAX_KDF_CALLS = 8192L
    private fun ByteArray.u8(i: Int) = this[i].toInt() and 255
    private fun ByteArray.u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
    private fun ByteArray.u32(i: Int) = u16(i).toLong() or (u16(i + 2).toLong() shl 16)
    private fun bad(detail: String): Nothing = throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, detail)
    private fun unsupported(detail: String): Nothing = throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_ENCRYPTION, detail)
    private fun passwordFailure(): Nothing = throw LowSpaceException(LowSpaceFailure.WRONG_PASSWORD,
        "Wrong password or damaged encrypted RAR4 header")

    fun matches(source: RandomAccessSource): Boolean {
        if (source.length < PREFIX) return false
        val prefix = LowSpaceZipFormat.readBytes(source, 0, PREFIX.toInt())
        return prefix.copyOfRange(0, marker.size).contentEquals(marker) &&
            prefix.u8(9) == 0x73 && prefix.u16(10) and 0x80 != 0
    }

    private class Header(
        override val prefix: ByteArray,
        override val originalEnd: ByteArray,
        private val nonces: LowSpaceRarHiddenNonces,
        override val proof: LowSpaceRar5Hidden.Proof
    ) : RarHiddenHeader {
        override fun trailer(password: ByteArray?, checkCancelled: () -> Unit): ByteArray {
            if (password == null || password.isEmpty()) throw LowSpaceException(LowSpaceFailure.PASSWORD_REQUIRED, "RAR4 encrypted filenames require a password")
            checkCancelled()
            // Every new legacy end header derives a fresh key and IV from
            // its own salt. The archive main hidden flag remains unchanged.
            val salt = nonces.fresh()
            return RustBridge.lowspaceRar4EncryptedEnd(salt, password)?.takeIf { it.size == 24 } ?: passwordFailure()
        }
    }

    fun parse(source: RandomAccessSource, limits: LowSpaceLimits, structureLimit: Long, allowEmpty: Boolean,
              password: ByteArray?, checkCancelled: () -> Unit = {}): StoredArchive {
        if (!matches(source)) bad("Missing encrypted RAR4 signature")
        if (password == null || password.isEmpty()) throw LowSpaceException(LowSpaceFailure.PASSWORD_REQUIRED, "RAR4 encrypted filenames require a password")
        if (!RustBridge.isLoaded()) unsupported("RAR4 encrypted filenames require the native codec")
        val length = source.length
        val prefix = LowSpaceZipFormat.readBytes(source, 0, PREFIX.toInt())
        val main = prefix.copyOfRange(marker.size, prefix.size)
        if (main.size != MAIN_SIZE || main.u16(5) != MAIN_SIZE || main.u16(3) !in listOf(0x80, 0x88) ||
            (CRC32().apply { update(main, 2, main.size - 2) }.value.toInt() and 65535) != main.u16(0)) {
            unsupported("Unsupported RAR4 encrypted main framing")
        }
        // Only the ephemeral projection clears MHD_PASSWORD. Never use this
        // normalized main header for archive publication or journal replay.
        main[3] = (main.u8(3) and 0x7f).toByte()
        val mainCrc = CRC32().apply { update(main, 2, main.size - 2) }.value.toInt()
        main[0] = mainCrc.toByte()
        main[1] = (mainCrc ushr 8).toByte()
        val structure = LowSpaceRarFormat.StructureHash(structureLimit)
        val nonces = LowSpaceRarHiddenNonces(8)
        val stamps = arrayListOf(LowSpaceRar5Hidden.Stamp(0, prefix.size, sha256Hex(prefix)))
        structure.add(0, prefix)
        val segments = arrayListOf(LowSpaceRar5Hidden.Segment(marker.size.toLong(), marker.size.toLong(), main, MAIN_SIZE, 0))
        var physical = PREFIX
        var virtual = PREFIX
        var metadataBytes = PREFIX
        val metadataBudget = (Runtime.getRuntime().maxMemory() / 128L).coerceIn(1024 * 1024L, 4 * 1024 * 1024L)
        var prefixWork = 0L
        var originalEnd: ByteArray? = null
        var commentEnd: Long? = null
        val scan = LowSpaceRar4HeaderScan.open(source, password, metadataBudget, checkCancelled)
        try {
            while (true) {
                checkCancelled()
                val record = scan.next() ?: passwordFailure()
                val header = record.plain
                val raw = record.raw
                var retained = false
                try {
                    if (record.physical != physical || header.size < 7 || header.u16(5) != header.size) passwordFailure()
                    val disk = 8 + ((header.size + 15) and -16)
                    if (disk != raw.size || disk > metadataBudget - metadataBytes) unsupported("RAR4 encrypted metadata exceeds its bounded budget")
                    metadataBytes += disk
                    nonces.observe(raw)
                    // Legacy member payload salts also feed the same KDF;
                    // never select an observed one for a new end message.
                    if (header.u8(2) in listOf(0x74, 0x7a) && header.size >= 32 && header.u16(3) and 0x400 != 0) {
                        val nameStart = if (header.u16(3) and 0x100 != 0) 40 else 32
                        val saltAt = nameStart + header.u16(26)
                        if (saltAt > header.size - 8) bad("Invalid RAR4 payload salt")
                        nonces.observe(header, saltAt)
                    }
                    val end = header.contentEquals(LowSpaceRarFormat.endHeader)
                    val comment = if (!end && header.u8(2) == 0x7a) {
                        if (segments.size != 1 || commentEnd != null) unsupported("RAR4 encrypted attached or duplicate comment")
                        LowSpaceRarHiddenMetadata.rar4(header)
                    } else null
                    val packed = if (end) 0L else if (comment != null) comment.packed else {
                        if (header.u8(2) != 0x74 || header.size < 33) unsupported("RAR4 encrypted auxiliary records are not supported")
                        val flags = header.u16(3)
                        val upper = if (flags and 0x100 != 0) {
                            if (header.size < 40) bad("Truncated large RAR4 member header")
                            header.u32(32)
                        } else 0L
                        if (upper > Int.MAX_VALUE) bad("RAR4 member size exceeds signed offsets")
                        (upper shl 32) or header.u32(7)
                    }
                    if (packed > length - physical - disk) bad("Truncated encrypted RAR4 data")
                    val segment = LowSpaceRar5Hidden.Segment(virtual, physical, header, disk, packed)
                    if (end) {
                        if (segment.physicalEnd != length || !scan.exhausted()) bad("Trailing encrypted RAR4 data")
                        originalEnd = raw
                    } else if (comment != null) {
                        checkCancelled()
                        val payload = LowSpaceZipFormat.readBytes(source, segment.physicalData, packed.toInt())
                        try {
                            comment.verify(payload, password)
                            stamps += LowSpaceRar5Hidden.Stamp(segment.physicalData, payload.size, sha256Hex(payload))
                            structure.add(segment.physicalData, payload)
                            commentEnd = segment.physicalEnd
                        } finally {
                            payload.fill(0)
                        }
                    } else {
                        if (physical > LowSpaceRarFormat.MAX_REPLAY_BYTES || physical > MAX_PREFIX_WORK - prefixWork) {
                            unsupported("RAR4 encrypted full-prefix proof exceeds its bounded budget")
                        }
                        prefixWork += physical
                    }
                    stamps += LowSpaceRar5Hidden.Stamp(physical, raw.size, sha256Hex(raw))
                    structure.add(physical, raw)
                    if (comment == null) {
                        segments += segment
                        retained = true
                        virtual = segment.virtualEnd
                    }
                    physical = segment.physicalEnd
                    if (end) break
                } finally {
                    if (!retained) header.fill(0)
                }
            }
            val projected = LowSpaceRar5Hidden.Projection(source, marker, segments, virtual)
            val layout = LowSpaceRarFormat.parse(projected, limits, structureLimit, allowEmpty, authenticatedLegacyProjection = true)
            if (layout.rarEmptyBoundary != PREFIX || layout.rarUserMetadata) unsupported("RAR4 encrypted auxiliary metadata is not supported")
            // Legacy headers have no independent password-check field. In
            // addition to every header CRC and exact known ENDARC, require
            // payload authentication for every nonempty regular member in
            // the engine's all-members encrypted preflight.
            if (layout.entries.any { !it.isDirectory && !it.encrypted &&
                    !(it.size == 0L && it.dataOffset == it.memberEndOffset && it.crc32 == 0L) }) {
                unsupported("RAR4 hidden mixed plaintext payloads are not supported")
            }
            val hidden = Header(prefix, checkNotNull(originalEnd), nonces, LowSpaceRar5Hidden.Proof(stamps, length))
            fun segmentAt(offset: Long): LowSpaceRar5Hidden.Segment = segments.binarySearchBy(offset) { it.virtual }
                .takeIf { it >= 0 }?.let { segments[it] } ?: bad("Invalid encrypted RAR4 member geometry")
            val mapped = layout.entries.map { entry ->
                val segment = segmentAt(entry.memberStartOffset)
                if (entry.dataOffset != segment.virtualData || entry.memberEndOffset != segment.virtualEnd) bad("Invalid encrypted RAR4 payload geometry")
                val replay = if (entry.rarReplayIndex >= 0) segmentAt(entry.rarReplayStart).physical else -1L
                entry.copy(memberStartOffset = segment.physical, dataOffset = segment.physicalData,
                    memberEndOffset = segment.physicalEnd, rarReplayStart = replay, rarHidden = hidden)
            }
            // Replay can rederive preceding encrypted file/header keys on
            // every reverse cut. Count actual dependency ordinal rather
            // than allowing a byte-light solid archive to evade admission.
            val replayCalls = mapped.sumOf { if (it.isDirectory) 0L else (it.rarReplayIndex.coerceAtLeast(0) + 1L) * 8L }
            val n = mapped.size.toLong() + 2
            val commentCalls = if (commentEnd != null) 4 * n else 0L
            // A new ENDARC can introduce one additional salt and evict an
            // initial-cipher cache entry. Model two retained-index parses per
            // one-file cut; both payload replay and CMT have independent costs.
            val headerCalls = 2L * (n + 1) * (scan.misses + 2L)
            if (headerCalls + replayCalls + commentCalls > MAX_KDF_CALLS) unsupported("RAR4 encrypted replay KDF work exceeds its bounded budget")
            checkCancelled()
            return StoredArchive(mapped, length, rarStructureSha = structure.finish(), rarEmptyBoundary = commentEnd ?: PREFIX, rarUserMetadata = commentEnd != null, rarHidden = hidden)
        } finally {
            scan.close()
            segments.forEach { it.plaintext.fill(0) }
        }
    }
}
