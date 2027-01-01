package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import java.util.zip.CRC32

/** CRC-checked physical framing for RAR5/7 reverse cuts; rars owns member decoding. */
internal object LowSpaceRar5 {
    private const val MAX_HEADER = 65536
    private const val MAX_COPY_ARCHIVE = 32L * 1024 * 1024
    private const val MAX_COPY_ENTRIES = 256
    private const val MAX_COPY_REFERENCES = 64
    private const val MAX_COPY_OUTPUT = 64L * 1024 * 1024
    private val signature = byteArrayOf(82, 97, 114, 33, 26, 7, 1, 0)
    val endHeader get() = byteArrayOf(25, -78, 58, 53, 3, 5, 0, 0)
    const val PREFIX_SIZE = 16L
    // Published BLAKE2sp digest of the empty payload.
    private const val EMPTY_BLAKE2SP = "dd0e891776933f43c7d032b08a917e25741f8aa9a12c12e1cac8801500f2ca4f"
    // Same ceiling as RAR5_DICT_LIMIT_DEFAULT in the native Molt reader.
    private const val MAX_DICTIONARY = 64L * 1024 * 1024
    const val MAX_QO_PREFIX = 256
    private const val MAX_QO_BYTES = 8L * 1024 * 1024
    private const val MAX_QO_MEMBERS = 4096
    // RR renewals authenticate every packed byte of the retained prefix.
    // Allow more bytes at low percentages and stronger protection on small
    // archives; the native planner imposes the same parity-work ceiling as
    // the earlier 8 MiB / 20% profile.
    const val MAX_RR_PREFIX = 32L * 1024 * 1024
    const val MAX_RR_TRAILER = 2 * 1024 * 1024
    private const val MAX_RR_MEMBERS = 256
    private const val MAX_RR_PERCENT = 100
    private const val MAX_COMMENT = 64 * 1024
    // Signature, at most three bounded headers, creator/comment payloads, and ENDARC.
    const val MAX_EMPTY_SIZE = PREFIX_SIZE + 3 * MAX_HEADER + 4096 + MAX_COMMENT + 8

    fun matches(source: RandomAccessSource) = source.length >= 8 &&
        LowSpaceZipFormat.readBytes(source, 0, 8).contentEquals(signature)

    private fun invalid(): Nothing = throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Invalid RAR5 block")
    private fun unsupported(): Nothing = throw LowSpaceException(
        LowSpaceFailure.UNSUPPORTED_METHOD, "Unsupported RAR5 layout for in-place extraction"
    )

    private class Cursor(val bytes: ByteArray, var pos: Int = 0) {
        fun take(count: Int): ByteArray {
            if (count < 0 || count > bytes.size - pos) invalid()
            val start = pos
            pos += count
            return bytes.copyOfRange(start, pos)
        }

        fun number(): Long {
            var value = 0L
            for (shift in 0..56 step 7) {
                if (pos >= bytes.size) invalid()
                val byte = bytes[pos++].toInt() and 255
                value = value or ((byte and 127).toLong() shl shift)
                if (byte < 128) return value
            }
            // A writer can reserve all ten vint bytes. With a signed Long
            // offset only a zero terminator is representable in slot ten.
            if (pos < bytes.size && bytes[pos++].toInt() == 0) return value
            invalid()
        }

        fun small(): Int = number().takeIf { it <= Int.MAX_VALUE }?.toInt() ?: invalid()
        fun word(): Long = take(4).foldRight(0L) { b, n -> (n shl 8) or (b.toLong() and 255) }
        fun quad(): Long = take(8).foldRight(0L) { b, n -> (n shl 8) or (b.toLong() and 255) }
    }

    private fun readTimes(field: Cursor): MoltFileTimes.Rar5TimeHint {
        val flags = field.small()
        if (flags and 31 != flags || flags and 16 != 0 && flags and 1 == 0) unsupported()
        val count = Integer.bitCount(flags and 14)
        val unix = flags and 1 != 0
        val values = LongArray(count) { if (unix) field.word() else field.quad() }
        val nanos = if (flags and 16 != 0) LongArray(count) {
            field.word().also { if (it >= 1_000_000_000L) invalid() }
        } else null
        if (field.pos != field.bytes.size) invalid()
        if (flags and 2 == 0) return MoltFileTimes.Rar5TimeHint()
        val modified = if (unix) MoltFileTimes.rar5UnixMillis(values[0], nanos?.get(0) ?: 0L)
        else MoltFileTimes.fileTimeMillis(values[0])
        return MoltFileTimes.Rar5TimeHint(declared = true, millis = modified)
    }

    private fun header(source: RandomAccessSource, offset: Long): Cursor {
        val left = source.length - offset
        if (left < 7) invalid()
        // The header length itself is at most three bytes. Do not read into
        // an unrelated member just to determine a short main header's extent.
        val prefix = Cursor(LowSpaceZipFormat.readBytes(source, offset, 7), 4)
        val size = prefix.small()
        if (prefix.pos - 4 > 3 || size !in 2..(MAX_HEADER - prefix.pos) || prefix.pos + size > left) invalid()
        val bytes = LowSpaceZipFormat.readBytes(source, offset, prefix.pos + size)
        val cursor = Cursor(bytes)
        val crc = cursor.word()
        if (crc != CRC32().apply { update(bytes, 4, bytes.size - 4) }.value ||
            cursor.small() != size || cursor.pos != prefix.pos
        ) invalid()
        return cursor
    }

    /** Only hidden-header RAR5 starts with a CRC-checked HEAD_CRYPT block.
     * Its credential is checked by the encrypted-header layout reader. */
    fun hasEncryptedHeaders(source: RandomAccessSource): Boolean =
        matches(source) && header(source, signature.size.toLong()).small() == 4

    data class QuickOpen(val offset: Long, val original: ByteArray, val cleared: ByteArray)
    data class RecoveryGroup(val start: Int, val end: Int, val reclaimed: Long)
    data class Recovery(val offset: Long, val percent: Int, val groups: List<RecoveryGroup> = emptyList())
    data class RecoveryCut(val original: ByteArray, val replacement: ByteArray, val trailer: ByteArray)
    private class RecoveryLocator(val offset: Long, val original: ByteArray, val first: Int, val after: Int) {
        fun relocate(boundary: Long, withoutQuickOpen: ByteArray? = null): ByteArray {
            if (boundary !in original.size.toLong()..offset || boundary > MAX_RR_PREFIX) unsupported()
            var value = boundary - signature.size
            val next = (withoutQuickOpen ?: original).clone()
            for (i in first until after) {
                val b = (value and 127).toInt()
                value = value ushr 7
                next[i] = (if (i < after - 1) b or 128 else b).toByte()
            }
            if (value != 0L) unsupported()
            // Main header CRC is stored after the 8-byte archive signature.
            val crc = CRC32().apply { update(next, signature.size + 4, next.size - signature.size - 4) }.value
            repeat(4) { next[signature.size + it] = (crc ushr (it * 8)).toByte() }
            return next
        }
    }
    private data class Main(val header: ByteArray, val solid: Boolean, val metadata: Boolean,
                            val quick: QuickOpen?, val recovery: RecoveryLocator?) {
        val end: Long get() = 8L + header.size
    }

    private fun mainHeader(source: RandomAccessSource): Main {
        if (!matches(source)) invalid()
        val main = header(source, 8)
        if (main.small() != 1) unsupported()
        val flags = main.small()
        if (flags !in listOf(0, 1, 4, 5)) unsupported()
        val extra = if (flags and 1 != 0) main.small() else 0
        val archiveFlags = main.small()
        if (archiveFlags !in listOf(0, 4, 8, 12) || extra != main.bytes.size - main.pos) unsupported()
        var sawLocator = false
        var sawMetadata = false
        var quick: QuickOpen? = null
        var recovery: RecoveryLocator? = null
        while (main.pos < main.bytes.size) {
            val length = main.small()
            val recordStart = main.pos
            val field = Cursor(main.take(length))
            when (field.small()) {
                1 -> {
                    // WinRAR can reserve a locator even when there is no service to locate.
                    // Never leave a nonzero offset pointing past a future cut.
                    if (sawLocator) invalid()
                    sawLocator = true
                    val present = field.small()
                    if (present !in 0..3) unsupported()
                    if (present and 1 != 0) {
                        val start = recordStart + field.pos
                        val distance = field.number()
                        if (distance != 0L) {
                            if (main.bytes.size + signature.size > MAX_QO_PREFIX ||
                                distance > Long.MAX_VALUE - signature.size) unsupported()
                            // Preserve the vint width; do not shift any original member.
                            val cleared = main.bytes.clone()
                            for (i in start until recordStart + field.pos - 1) cleared[i] = 0x80.toByte()
                            cleared[recordStart + field.pos - 1] = 0
                            val crc = CRC32().apply { update(cleared, 4, cleared.size - 4) }.value
                            repeat(4) { cleared[it] = (crc ushr (it * 8)).toByte() }
                            quick = QuickOpen(signature.size + distance, signature + main.bytes, signature + cleared)
                        }
                    }
                    if (present and 2 != 0) {
                        val start = recordStart + field.pos + signature.size
                        val distance = field.number()
                        if (distance != 0L) {
                            if (archiveFlags and 8 == 0 || main.bytes.size + signature.size > MAX_QO_PREFIX ||
                                distance > MAX_RR_PREFIX - signature.size) unsupported()
                            recovery = RecoveryLocator(signature.size + distance, signature + main.bytes,
                                start, recordStart + field.pos + signature.size)
                        }
                    }
                }
                2 -> {
                    // Display-only original name/time: keep the bytes; never resolve this name.
                    if (sawMetadata) invalid()
                    sawMetadata = true
                    val present = field.small()
                    if (present !in 0..15) unsupported()
                    if (present and 1 != 0) {
                        val raw = field.take(field.small())
                        val end = raw.indexOf(0).let { if (it < 0) raw.size else it }
                        try { raw.decodeToString(endIndex = end, throwOnInvalidSequence = true).let {} }
                        catch (_: java.nio.charset.CharacterCodingException) { invalid() }
                    }
                    if (present and 2 != 0) field.take(if (present and 12 == 4) 4 else 8)
                }
                else -> unsupported()
            }
            if (field.pos != field.bytes.size) invalid()
        }
        if (archiveFlags and 8 != 0 && recovery == null) unsupported()
        // Only the verified QO-before-RR profile is supported: the recovery
        // payload authenticates the complete preceding archive including QO.
        if (quick != null && recovery != null && quick.offset >= recovery.offset) unsupported()
        return Main(main.bytes, archiveFlags and 4 != 0, sawMetadata, quick, recovery)
    }

    /** Every discarded byte must belong to a verified cache record whose data
     * is an exact copy of a real regular-file/directory header. */
    private fun validateQuickOpen(source: RandomAccessSource, quickStart: Long, data: Long, end: Long,
                                  entries: List<StoredMember>, checksum: Long?) {
        var pos = data
        var previous = -1L
        var count = 0
        val crc = CRC32()
        while (pos < end) {
            val h = header(source, pos)
            val length = h.bytes.size
            if (length > end - pos || ++count > entries.size || h.number() != 0L) invalid()
            val distance = h.number()
            if (distance > quickStart) invalid()
            val at = quickStart - distance
            if (at <= previous) invalid()
            val idx = entries.binarySearchBy(at) { it.memberStartOffset }
            if (idx < 0) unsupported()
            val cached = h.take(h.small())
            if (h.pos != h.bytes.size || cached.size.toLong() != entries[idx].dataOffset - at ||
                !cached.contentEquals(LowSpaceZipFormat.readBytes(source, at, cached.size))) invalid()
            crc.update(h.bytes)
            pos += length
            previous = at
        }
        if (checksum != null && crc.value != checksum) invalid()
    }

    /** A journal may rewrite only the CRC and the quick-open value from nonzero
     * to padded zero at its original width. Rule applies on save and recovery. */
    fun validQuickTransition(old: ByteArray, cleared: ByteArray, offset: Long): Boolean {
        if (old.size !in 16..MAX_QO_PREFIX || old.size != cleared.size) return false
        val view = object : RandomAccessSource {
            override val length = old.size.toLong()
            override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                old.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
            }
            override fun close() = Unit
        }
        return try {
            val main = mainHeader(view)
            val quick = main.quick
            main.recovery == null && quick != null && quick.offset == offset && quick.original.contentEquals(old) && quick.cleared.contentEquals(cleared)
        } catch (_: LowSpaceException) { false }
    }

    private fun prefixView(bytes: ByteArray) = object : RandomAccessSource {
        override val length = bytes.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
        }
        override fun close() = Unit
    }

    fun recoveryOffset(prefix: ByteArray): Long? {
        if (prefix.size !in 16..MAX_QO_PREFIX) return null
        return try {
            val locator = mainHeader(prefixView(prefix)).recovery
            locator?.takeIf { it.original.contentEquals(prefix) }?.offset
        } catch (_: LowSpaceException) { null }
    }

    /** A recovery-record transaction may relocate only the existing locator;
     * recreating a different main header would invalidate its original proof. */
    fun validRecoveryTransition(old: ByteArray, replacement: ByteArray, boundary: Long, oldSize: Long): Boolean {
        if (old.size !in 16..MAX_QO_PREFIX || old.size != replacement.size || boundary !in old.size.toLong()..MAX_RR_PREFIX) return false
        return try {
            val main = mainHeader(prefixView(old))
            val locator = main.recovery ?: return false
            locator.original.contentEquals(old) && locator.offset in (boundary + 1) until oldSize &&
                (main.quick == null || main.quick.offset > boundary) &&
                locator.relocate(boundary, main.quick?.cleared).contentEquals(replacement)
        } catch (_: LowSpaceException) { false }
    }

    private fun requireRecoveryMemory(bytes: Long) {
        val runtime = Runtime.getRuntime()
        val max = runtime.maxMemory()
        val live = runtime.totalMemory() - runtime.freeMemory()
        val reserve = (max / 4L).coerceIn(8L * 1024 * 1024, 64L * 1024 * 1024)
        // Keep both JVM source windows and the native parity/verification
        // working set conservative even on a small or already busy heap.
        if (bytes > max / 8L || bytes > (max - live - reserve) / 2L) {
            throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_METHOD, "RAR recovery renewal exceeds available memory")
        }
    }

    private fun readBounded(source: RandomAccessSource, at: Long, size: Int): ByteArray {
        if (size < 0 || at < 0 || size > source.length - at) invalid()
        val bytes = ByteArray(size)
        var pos = 0
        while (pos < size) {
            val n = minOf(64 * 1024, size - pos)
            source.readFully(at + pos, bytes, pos, n)
            pos += n
        }
        return bytes
    }

    private fun vint(value: Long): ByteArray {
        var n = value
        return buildList<Byte> {
            do {
                val b = (n and 127).toInt()
                n = n ushr 7
                add((if (n != 0L) b or 128 else b).toByte())
            } while (n != 0L)
        }.toByteArray()
    }

    private fun crcBytes(data: ByteArray): ByteArray {
        val crc = CRC32().apply { update(data) }.value
        return ByteArray(4) { (crc ushr (it * 8)).toByte() }
    }

    /** A redirected record contains no packed data: its keyed CRC is the
     * MAC of empty data, not of the target's logical bytes. Reuse the exact
     * native empty encrypted-directory verifier with a canonical in-memory
     * empty-data envelope containing the original crypt record and MAC.
     * No archive header is rewritten and this envelope never emits output;
     * the original referenced ciphertext is authenticated separately. */
    private fun copyVerifier(encryption: ByteArray, mac: Long): ByteArray {
        val extra = vint(encryption.size.toLong()) + encryption
        val fields = byteArrayOf(2, 1) + vint(extra.size.toLong()) +
            byteArrayOf(5, 0) + vint(0x4000) +
            ByteArray(4) { (mac ushr (8 * it)).toByte() } +
            byteArrayOf(0, 1, 1, 118) + extra
        val block = vint(fields.size.toLong()) + fields
        return crcBytes(block) + block
    }

    private fun recoveryHeader(payloadSize: Int, payloadCrc: ByteArray, percent: Int): ByteArray {
        val size = vint(payloadSize.toLong())
        val extra = byteArrayOf(2, 7, percent.toByte())
        val fields = byteArrayOf(3, 7) + vint(extra.size.toLong()) + size +
            byteArrayOf(4) + size + byteArrayOf(0) + payloadCrc +
            byteArrayOf(0, 0, 2, 82, 82) + extra
        val block = vint(fields.size.toLong()) + fields
        return crcBytes(block) + block
    }

    private fun residualSize(boundary: Long, percent: Int): Long {
        val bytes = RustBridge.lowspaceRar5RecoverySize(boundary, percent)
        if (bytes <= 0 || bytes > MAX_RR_TRAILER - MAX_HEADER) unsupported()
        return boundary + recoveryHeader(bytes, ByteArray(4), percent).size + bytes + endHeader.size
    }

    /** Small records can increase parity overhead when the next shard starts.
     * Drop those non-shrinking intermediate boundaries, grouping the adjacent
     * outputs into a single positive-reclaim transaction. This plan is purely
     * geometric; no parity is generated during inspection. */
    private fun planRecoveryGroups(entries: List<StoredMember>, emptyBoundary: Long,
                                   archiveSize: Long, percent: Int): List<RecoveryGroup> {
        if (entries.isEmpty()) return emptyList()
        data class Boundary(val count: Int, val size: Long)
        val stack = ArrayList<Boundary>()
        stack += Boundary(0, residualSize(emptyBoundary, percent))
        for (i in 1..entries.size) {
            val size = if (i == entries.size) archiveSize else residualSize(entries[i].memberStartOffset, percent)
            if (size <= stack.first().size) {
                if (i == entries.size) unsupported()
                continue
            }
            while (stack.size > 1 && stack.last().size >= size) stack.removeAt(stack.lastIndex)
            stack += Boundary(i, size)
        }
        return stack.zipWithNext { before, after ->
            if (after.count - before.count > MoltBatchWindow.MAX_FILES) unsupported()
            RecoveryGroup(before.count, after.count, after.size - before.size)
        }
    }

    /** Build a new independent recovery record protecting the exact retained
     * packed bytes, including the already-relocated main locator. The previous
     * record is never used as parity for a new prefix. */
    fun recoveryCut(source: RandomAccessSource, boundary: Long, percent: Int,
                    checkCancelled: () -> Unit): RecoveryCut {
        checkCancelled()
        val main = mainHeader(source)
        val locator = main.recovery ?: unsupported()
        if (main.quick != null && boundary >= main.quick.offset) unsupported()
        val normalized = locator.relocate(boundary, main.quick?.cleared)
        // Size and parity work are validated before allocating the packed
        // prefix or entering JNI, including for regenerated large metadata.
        requireRecoveryMemory(residualSize(boundary, percent))
        val prefix = readBounded(source, 0, boundary.toInt())
        normalized.copyInto(prefix)
        val parity = try {
            RustBridge.lowspaceBuildRar5Recovery(prefix, percent) ?: unsupported()
        } finally {
            prefix.fill(0)
        }
        if (parity.isEmpty() || parity.size > MAX_RR_TRAILER - MAX_HEADER) unsupported()
        checkCancelled()
        // Plain RR service with mandatory recovery-percent extra field.
        val trailer = recoveryHeader(parity.size, crcBytes(parity), percent) + parity + endHeader
        if (trailer.size > MAX_RR_TRAILER) unsupported()
        return RecoveryCut(locator.original, normalized, trailer)
    }

    fun solidPrefix(source: RandomAccessSource): ByteArray {
        val main = mainHeader(source)
        if (!main.solid) invalid()
        // This virtual replay contains only the required dictionary history.
        // Its main header preserves the original solid flag but must not point
        // at a quick-open cache that is outside the virtual source.
        if (main.recovery != null) {
            // No recovery service is present in this synthetic decoding view.
            // The main header need only carry the real solid archive flag;
            // preserving its RR locator or protection flag would misrepresent
            // the virtual extent. Original physical framing is never changed.
            val block = byteArrayOf(3, 1, 0, 4)
            return signature + crcBytes(block) + block
        }
        return main.quick?.cleared ?: (signature + main.header)
    }

    fun parse(source: RandomAccessSource, limits: LowSpaceLimits, structureLimit: Long = Long.MAX_VALUE,
              allowEmpty: Boolean = false): StoredArchive =
        parseLayout(source, limits, structureLimit, allowEmpty, restoringVisibleOriginal = false)

    /** Layout-only validation of an old visible RAR5 before-window for undo.
     * The recovery caller first authenticates its durable byte evidence.
     * Never use for extraction, admission, or a destructive redo. */
    fun parseForRollback(source: RandomAccessSource, limits: LowSpaceLimits,
                         structureLimit: Long = Long.MAX_VALUE, allowEmpty: Boolean = false): StoredArchive =
        parseLayout(source, limits, structureLimit, allowEmpty, restoringVisibleOriginal = true)

    private fun parseLayout(source: RandomAccessSource, limits: LowSpaceLimits, structureLimit: Long,
                            allowEmpty: Boolean, restoringVisibleOriginal: Boolean): StoredArchive {
        val main = mainHeader(source)
        // Replaying preceding history in reverse extraction is bounded. No
        // unbounded quadratic traversal or disk-backed decode workspace.
        val replayWindow = LowSpaceRarFormat.ReplayWindow(main.solid, main.end)
        val passwordWork = if (restoringVisibleOriginal) null else MoltRarPasswordWork.rar5(main.solid)
        val structure = LowSpaceRarFormat.StructureHash(structureLimit)
        structure.add(0, signature)
        structure.add(8, main.header)
        replayWindow.metadata(main.end.toInt())
        var offset = main.end
        var commentEnd: Long? = null
        var creatorSeen = false
        var sawQuickOpen = false
        var recovery: Recovery? = null
        if (main.recovery != null) {
            if (!RustBridge.isLoaded() || main.recovery.offset > MAX_RR_PREFIX ||
                source.length > MAX_RR_PREFIX + MAX_RR_TRAILER) unsupported()
            requireRecoveryMemory(source.length)
        }
        var total = 0L
        var copyCount = 0
        var copiedBytes = 0L
        // Bounded set of exact wire names, so a reference cannot resolve
        // through a separator-normalized or otherwise aliased target name.
        val copyEligiblePaths = HashMap<String, Long>()
        var encryptedCopies: Boolean? = null
        val entries = ArrayList<StoredMember>()
        val names = HashSet<String>()
        val indexBudget = MoltRarIndexBudget()
        while (true) {
            val h = header(source, offset)
            structure.add(offset, h.bytes)
            replayWindow.metadata(h.bytes.size)
            val data = offset + h.bytes.size
            val kind = h.small()
            val flags = h.small()
            if (kind == 5) {
                if (flags !in listOf(0, 4) || h.number() != 0L || h.pos != h.bytes.size || data != source.length) unsupported()
                if ((main.quick != null) != sawQuickOpen || (main.recovery != null) != (recovery != null)) invalid()
                break
            }
            // RR is the only allowed trailing service following QO. Both
            // will be replaced in one member cut, preserving parity coverage.
            if (recovery != null || (sawQuickOpen && (kind != 3 || main.recovery?.offset != offset))) unsupported()
            if (flags > 3 && !(kind == 3 && (flags == 6 || main.recovery?.offset == offset && flags == 7))) unsupported()
            val extra = if (flags and 1 != 0) h.small() else 0
            val packed = if (flags and 2 != 0) h.number() else 0L
            if (packed > source.length - data) invalid()
            val end = data + packed
            if (kind == 3 && main.recovery?.offset == offset) {
                if (flags !in listOf(3, 7) || packed !in 1L..(MAX_RR_TRAILER - MAX_HEADER).toLong()) unsupported()
                val fileFlags = h.small()
                if (fileFlags !in listOf(0, 4) || h.number() != packed || h.small() != 0) unsupported()
                val checksum = if (fileFlags == 4) h.word() else null
                if (h.small() != 0 || h.small() !in 0..1 || !h.take(h.small()).contentEquals(byteArrayOf(82, 82))) unsupported()
                if (extra != h.bytes.size - h.pos) invalid()
                val field = Cursor(h.take(h.small()))
                if (field.small() != 7) unsupported()
                val percent = field.small()
                if (percent !in 1..MAX_RR_PERCENT || field.pos != field.bytes.size || h.pos != h.bytes.size) unsupported()
                // Canonical geometry and work must match before allocating
                // or reading the protected prefix, not after parity computation.
                val generatedLimit = RustBridge.lowspaceRar5RecoverySize(offset, percent).toLong()
                // Recent writers split long parity rows into bounded column
                // chunks; older writers may retain one canonical large row.
                // JNI verifies exact allowed geometry and all states/parity.
                if (generatedLimit <= 0 || packed > generatedLimit ||
                    (offset <= 200L * 65536 && packed != generatedLimit)) unsupported()
                val payload = readBounded(source, data, packed.toInt())
                if (checksum != null && CRC32().apply { update(payload) }.value != checksum) invalid()
                val prefix = readBounded(source, 0, offset.toInt())
                val valid = try {
                    RustBridge.lowspaceVerifyRar5Recovery(prefix, payload, percent)
                } finally {
                    prefix.fill(0)
                }
                if (!valid) throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "RAR recovery record failed verification")
                recovery = Recovery(offset, percent)
                offset = end
                continue
            }
            if (kind == 3 && main.quick?.offset == offset) {
                if (entries.isEmpty() || packed !in 1..MAX_QO_BYTES || flags !in listOf(2, 3, 6)) unsupported()
                val fileFlags = h.small()
                if (fileFlags !in listOf(0, 4) || h.number() != packed || h.small() != 0) unsupported()
                val checksum = if (fileFlags == 4) h.word() else null
                if (h.small() != 0 || h.small() !in 0..1 || !h.take(h.small()).contentEquals(byteArrayOf(81, 79))) unsupported()
                if (extra != h.bytes.size - h.pos) invalid()
                if (flags and 1 != 0 && (h.small() != 1 || h.small() != 7 || h.pos != h.bytes.size)) unsupported()
                validateQuickOpen(source, offset, data, end, entries, checksum)
                sawQuickOpen = true
                offset = end
                continue
            }
            // Only a leading, bounded, independently checksummed, plain service may
            // be detached from the file records. Never treat file services as comments.
            if (kind == 3 && entries.isEmpty() && flags in listOf(2, 3, 6)) {
                val serviceFlags = h.small()
                if (serviceFlags != 4 || h.number() != packed || h.small() != 0) unsupported()
                val checksum = h.word()
                if (h.small() != 0 || h.small() !in 0..1) unsupported()
                val type = h.take(h.small()).decodeToString()
                if (extra != h.bytes.size - h.pos) invalid()
                if (flags and 1 != 0) {
                    // rars stores a zero-length supplementary service-data record.
                    if (type != "CMT" || h.small() != 1 || h.small() != 7 || h.pos != h.bytes.size) unsupported()
                }
                val isComment = when (type) {
                    "CMT" -> {
                        if (commentEnd != null || packed > MAX_COMMENT) unsupported()
                        true
                    }
                    "RARS" -> {
                        if (creatorSeen || packed !in 5L..4096L || flags != 6) unsupported()
                        creatorSeen = true
                        false
                    }
                    else -> unsupported()
                }
                val payload = LowSpaceZipFormat.readBytes(source, data, packed.toInt())
                if (CRC32().apply { update(payload) }.value != checksum) invalid()
                if (isComment) {
                    try { payload.decodeToString(throwOnInvalidSequence = true).let {} }
                    catch (_: java.nio.charset.CharacterCodingException) { invalid() }
                    commentEnd = end
                } else if (!payload.decodeToString().startsWith("rars/")) invalid()
                structure.add(data, payload)
                replayWindow.metadata(payload.size)
                offset = end
                continue
            }
            if (kind != 2) unsupported()
            val fileFlags = h.small()
            if (fileFlags > 7) unsupported()
            val directory = fileFlags and 1 != 0
            val size = h.number()
            val attrs = h.small()
            val mtime = if (fileFlags and 2 != 0) h.word() else null
            val crc = if (fileFlags and 4 != 0) h.word() else null
            val compression = h.small()
            val solidMember = compression and 64 != 0
            if (solidMember && !main.solid) unsupported()
            val version = compression and 63
            if (version > 1 || (version == 0 && compression ushr 14 != 0) ||
                compression ushr 21 != 0) unsupported()
            val method = (compression shr 7) and 7
            if (method > 5) unsupported()
            if (method != 0) {
                val power = (compression ushr 10) and 31
                val fraction = (compression ushr 15) and 31
                val dictionary = (32L + fraction) shl (power + 12)
                if (dictionary > MAX_DICTIONARY) throw LowSpaceException(
                    LowSpaceFailure.UNSUPPORTED_METHOD, "RAR5 dictionary exceeds the 64 MiB decoder limit"
                )
            }
            val host = h.small()
            when (host) {
                0 -> if (attrs and 0x408 != 0 || !directory && attrs and 0x10 != 0) unsupported()
                1 -> if (attrs and 0xf000 != (if (directory) 0x4000 else 0x8000)) unsupported()
                else -> unsupported()
            }
            val nameBytes = h.small()
            MoltRarIndexBudget.requireEncodedName(nameBytes)
            val name = try {
                h.take(nameBytes).decodeToString(throwOnInvalidSequence = true)
            } catch (_: java.nio.charset.CharacterCodingException) { invalid() }
            // The shared output/journal path representation normalizes backslashes.
            // On Unix a backslash in a RAR5 name is literal, not a separator.
            // Mapped high-ASCII names cannot be represented portably either.
            if ((host == 1 && '\\' in name) || '\ufffe' in name) unsupported()
            if (!directory && (name.endsWith('/') || name.endsWith('\\'))) invalid()
            if (extra != h.bytes.size - h.pos) invalid()
            var encrypted = false
            var kdfRounds = 0L
            var hasUsableCheckRecord = false
            var keyedChecksum = false
            var copyEncryptionExtra: ByteArray? = null
            var hash = false
            var emptyHash = false
            var copyTarget: String? = null
            var timestamps = false
            var extraTime = MoltFileTimes.Rar5TimeHint()
            while (h.pos < h.bytes.size) {
                val field = Cursor(h.take(h.small()))
                when (field.small()) {
                    1 -> {
                        if (encrypted || field.number() != 0L) unsupported()
                        val encryptionFlags = field.small()
                        val power = field.take(1)[0].toInt() and 255
                        if (encryptionFlags !in 0..3 || power > 20) unsupported()
                        kdfRounds = MoltRarPasswordWork.rar5Rounds(power)
                        // Salt + IV, then an optional password check and its checksum.
                        val hasPasswordCheck = encryptionFlags and 1 != 0
                        keyedChecksum = encryptionFlags and 2 != 0
                        val expected = 32 + if (hasPasswordCheck) 12 else 0
                        if (field.bytes.size - field.pos != expected) invalid()
                        if (hasPasswordCheck) {
                            val checkAt = field.pos + 32
                            val check = field.bytes.copyOfRange(checkAt, checkAt + 8)
                            val checksum = sha256Digest().digest(check)
                            hasUsableCheckRecord = check.any { it != 0.toByte() } &&
                                (0..<4).all { checksum[it] == field.bytes[checkAt + 8 + it] }
                        }
                        if (hasUsableCheckRecord && keyedChecksum) copyEncryptionExtra = field.bytes
                        encrypted = true
                    }
                    2 -> {
                        // A hash can replace CRC32 only when rars can verify this exact record.
                        if (hash || field.number() != 0L) unsupported()
                        if (field.bytes.size - field.pos != 32) invalid()
                        if (directory) emptyHash = field.take(32).toHex() == EMPTY_BLAKE2SP
                        hash = true
                    }
                    3 -> {
                        if (timestamps) invalid()
                        timestamps = true
                        extraTime = readTimes(field)
                    }
                    5 -> {
                        // Only the vendor's direct file-copy reference to an
                        // earlier ordinary member. Never a symlink, hardlink,
                        // absolute path, case alias, or reference chain.
                        if (copyTarget != null || field.number() != 5L || field.number() != 0L) unsupported()
                        val targetBytes = field.small()
                        MoltRarIndexBudget.requireEncodedName(targetBytes)
                        val rawTarget = try {
                            field.take(targetBytes).decodeToString(throwOnInvalidSequence = true)
                        } catch (_: java.nio.charset.CharacterCodingException) { invalid() }
                        if (field.pos != field.bytes.size ||
                            LowSpaceZipFormat.sanitizeRelativePath(rawTarget, false) != rawTarget
                        ) throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Unsafe RAR5 file-copy target")
                        copyTarget = rawTarget
                    }
                    else -> unsupported() // other dependencies and versioned files
                }
            }
            // Real WinRAR solid archives may mark directory metadata as
            // participating in the solid chain. No dictionary bytes are
            // consumed by a zero-size, stored directory; replay still counts
            // its header index. The archive-solid bit was checked above.
            if (directory && (size != 0L || packed != 0L || method != 0)) invalid()
            // Our native writer annotates visible, empty directory records with encryption
            // metadata too. They have no ciphertext: require a verifiable password check.
            if (directory && encrypted && (!hasUsableCheckRecord || crc == null || hash)) unsupported()
            if (directory && !encrypted && ((crc != null && crc != 0L) || (hash && !emptyHash))) invalid()
            if (!directory && crc == null && !hash) unsupported()
            // A zero-length regular member has the same unkeyed checksum
            // for every password. A missing/all-zero password-check sentinel
            // is not evidence of the current credential. Require a genuine
            // check record or a keyed CRC/BLAKE2sp that the native reader
            // verifies before any destructive cut, even if packed bytes exist.
            if (!directory && encrypted && size == 0L && !hasUsableCheckRecord && !keyedChecksum &&
                !restoringVisibleOriginal) {
                throw LowSpaceException(
                    LowSpaceFailure.UNSUPPORTED_ENCRYPTION,
                    "Empty RAR5 member has no verifiable password record or keyed checksum"
                )
            }
            val copySource = copyTarget?.let { targetName ->
                if (source is LowSpaceRar5Hidden.Projection || main.solid || main.quick != null ||
                    main.recovery != null || directory || solidMember || hash ||
                    method != 0 || packed != 0L || crc == null || (!encrypted && crc != 0L) ||
                    (encrypted && copyEncryptionExtra == null) || size <= 0L ||
                    source.length > MAX_COPY_ARCHIVE || entries.size >= MAX_COPY_ENTRIES ||
                    copyCount >= MAX_COPY_REFERENCES || size > MAX_COPY_OUTPUT - copiedBytes ||
                    entries.any { !it.isDirectory && it.encrypted != encrypted } ||
                    (!encrypted && entries.any { it.encrypted }) || targetName !in copyEligiblePaths) unsupported()
                val target = entries.firstOrNull { it.relativePath == targetName } ?: unsupported()
                if (target.isDirectory || target.encrypted != encrypted || target.rarCopySource != null ||
                    target.rarReplayIndex >= 0 || target.size != size || target.memberEndOffset > offset ||
                    target.dataOffset > target.memberEndOffset ||
                    (!target.rar5Encoded && target.memberEndOffset - target.dataOffset != size)) unsupported()
                if (!encrypted && target.crc32 == null) unsupported()
                if (encryptedCopies != null && encryptedCopies != encrypted) unsupported()
                encryptedCopies = encrypted
                // Every encrypted redirected member authenticates its own
                // password check + empty-data MAC AND independently decodes
                // the earlier encrypted source. Charge both derivations.
                if (encrypted) kdfRounds += copyEligiblePaths.getValue(targetName)
                val verifier = copyEncryptionExtra?.let { copyVerifier(it, checkNotNull(crc)) }
                ++copyCount
                copiedBytes += size
                RarCopySource(target.memberStartOffset, target.dataOffset, size, target.crc32,
                    target.memberEndOffset, target.rar5Encoded, verifier)
            }
            if (copyCount > 0 && (entries.size >= MAX_COPY_ENTRIES ||
                    (!directory && encrypted != encryptedCopies) ||
                    (directory && encrypted && encryptedCopies != true))) unsupported()
            val native = encrypted || (!directory && (method != 0 || hash || solidMember))
            if (!native && copySource == null && size != packed) invalid()
            if (native && !RustBridge.isLoaded()) unsupported()
            if (main.quick != null && entries.size >= MAX_QO_MEMBERS ||
                main.recovery != null && entries.size >= MAX_RR_MEMBERS) unsupported()
            if (entries.size >= limits.maxEntries || size > limits.maxEntryBytes || size > limits.maxTotalBytes - total) {
                throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "RAR5 exceeds extraction limits")
            }
            val relative = LowSpaceZipFormat.sanitizeRelativePath(name, directory)
                ?: throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Unsafe RAR5 path")
            if (copySource != null && relative != name) unsupported()
            val collision = LowSpaceZipFormat.collisionKey(relative)
            indexBudget.member(relative, collision)
            if (!names.add(collision)) {
                throw LowSpaceException(LowSpaceFailure.DUPLICATE_PATH, "Duplicate RAR5 path")
            }
            if (!directory && copySource == null) LowSpaceZipFormat.checkCompressionRatio(relative, packed, size, limits)
            val replay = replayWindow.member(offset, end, size, directory, solidMember)
            passwordWork?.member(directory, solidMember, kdfRounds)
            entries += StoredMember(relative, directory, offset, data, size, end,
                crc32 = copySource?.crc32 ?: if (encrypted || directory) null else crc,
                rar5Encoded = native, encrypted = encrypted,
                rarReplayIndex = replay.index, rarReplayBytes = replay.bytes, rarReplayStart = replay.start,
                modifiedMillis = if (directory) null else MoltFileTimes.rar5ModifiedMillis(mtime, extraTime),
                rarCopySource = copySource)
            if (entries.size <= MAX_COPY_ENTRIES && copySource == null && !directory && !solidMember &&
                (!encrypted || copyEncryptionExtra != null) && relative == name && size > 0L && crc != null) {
                copyEligiblePaths[relative] = kdfRounds
            }
            total += size
            offset = end
        }
        if (entries.isEmpty() && !allowEmpty) throw LowSpaceException(LowSpaceFailure.EMPTY, "Empty RAR5")
        LowSpaceZipFormat.requireConsistentOutputPaths(entries.asSequence().map { it.relativePath to it.isDirectory })
        val emptyBoundary = commentEnd ?: main.end
        val plannedRecovery = recovery?.let {
            it.copy(groups = planRecoveryGroups(entries, emptyBoundary, source.length, it.percent))
        }
        return StoredArchive(entries, source.length, rar5 = true, rarStructureSha = structure.finish(), rarEmptyBoundary = emptyBoundary, rarUserMetadata = main.metadata || commentEnd != null, rarQuickOpen = main.quick, rarRecovery = plannedRecovery)
    }
}
