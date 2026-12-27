package com.kerneldroid.karchiver.data.lowspace

import java.io.File
import java.nio.file.Files

/** A read-only structural proof for a deliberately selected PE + ZIP payload. */
internal data class MoltSfxSelection(val archive: File, val sourceIdentity: String)

internal fun isMoltSfxName(name: String): Boolean = name.endsWith(".exe", ignoreCase = true)

/** A .exe is never a generic archive or an invitation to execute the prefix. */
internal fun requireMoltSfxLayout(
    name: String,
    kind: LowSpaceFormatKind,
    source: RandomAccessSource,
    limits: LowSpaceLimits,
): ParsedZip64 {
    if (!isMoltSfxName(name) || kind != LowSpaceFormatKind.ZIP) {
        throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Not a PE self-extracting ZIP")
    }
    return LowSpaceZipFormat.parseForExtraction(source, limits).also {
        if (it.leadingBytes == 0L) {
            throw LowSpaceException(LowSpaceFailure.NON_CONTIGUOUS, "Missing validated PE stub")
        }
        LowSpaceZipFormat.requireUnsignedSfxPrefix(source, it.leadingBytes)
    }
}

/** Never launches code, writes an executable, or opens via a privileged actor. */
internal fun probeMoltSfx(
    archive: File,
    limits: LowSpaceLimits = LowSpaceLimits(),
    isCancelled: () -> Boolean = { false },
): MoltSfxSelection? {
    if (!isMoltSfxName(archive.name) || Files.isSymbolicLink(archive.toPath()) || isCancelled()) return null
    return try {
        val selected = archive.canonicalFile
        if (!isMoltSfxName(selected.name)) return null
        openDirectLowSpaceArchive(selected, writable = false).use { source ->
            val initialSize = source.length
            val reader = object : RandomAccessSource by source {
                override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                    var done = 0
                    do {
                        if (isCancelled()) throw LowSpaceException(LowSpaceFailure.CANCELLED, "Probe cancelled")
                        val take = minOf(64 * 1024, count - done)
                        source.readFully(offset + done, buffer, dstOffset + done, take)
                        done += take
                    } while (done < count)
                }
                override fun close() = Unit
            }
            requireMoltSfxLayout(selected.name, LowSpaceFormatDetector.detect(selected.name, reader), reader, limits)
            if (isCancelled() || source.length != initialSize || !source.verifyNamedSource()) null
            else MoltSfxSelection(selected, source.identity)
        }
    } catch (_: Exception) {
        null
    }
}
