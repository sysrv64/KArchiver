package com.kerneldroid.karchiver.data.lowspace

import android.system.Os
import android.system.OsConstants
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties

internal data class CutIntent(
    val archivePath: String,
    val destDir: String,
    val sourceId: String,
    val deleteEmptyZip: Boolean,
    val boundary: Long,
    val oldSize: Long,
    val newSize: Long,
    val oldFileSha: String,
    val newFileSha: String,
    val suffixSha: String,
    val remainingEntries: Int,
    val filesDone: Int,
    val filesTotal: Int,
    val reclaimedBytes: Long,
    val patch: ByteArray,
    val oldPatch: ByteArray
)

/**
 * Atomic, O(1)-size crash-recovery journal for in-place ZIP shrinking.
 * Stores binary trailer patches in sibling files rather than base64 properties so
 * large central directories (tens of thousands of files) never hit a 2 MiB ceiling.
 */
internal class LowSpaceZipJournal(private val dir: File) {
    private val stateFile = File(dir, "low-space-zip.state")
    private val patchFile = File(dir, "low-space-zip.patch")
    private val oldPatchFile = File(dir, "low-space-zip.oldpatch")
    private val tmpStateFile = File(dir, "low-space-zip.state.tmp")

    fun hasPending(): Boolean = stateFile.exists()

    fun saveIntent(intent: CutIntent) {
        dir.mkdirs()
        writeAtomic(patchFile, intent.patch)
        writeAtomic(oldPatchFile, intent.oldPatch)
        val props = Properties().apply {
            setProperty("version", "1")
            setProperty("phase", "CUT_INTENT")
            setProperty("archive", intent.archivePath)
            setProperty("dest", intent.destDir)
            setProperty("sourceId", intent.sourceId)
            setProperty("deleteEmpty", intent.deleteEmptyZip.toString())
            setProperty("boundary", intent.boundary.toString())
            setProperty("oldSize", intent.oldSize.toString())
            setProperty("newSize", intent.newSize.toString())
            setProperty("oldSha", intent.oldFileSha)
            setProperty("newSha", intent.newFileSha)
            setProperty("suffixSha", intent.suffixSha)
            setProperty("remaining", intent.remainingEntries.toString())
            setProperty("filesDone", intent.filesDone.toString())
            setProperty("filesTotal", intent.filesTotal.toString())
            setProperty("reclaimed", intent.reclaimedBytes.toString())
            setProperty("patchLen", intent.patch.size.toString())
            setProperty("patchSha", sha256Hex(intent.patch))
            setProperty("oldPatchSha", sha256Hex(intent.oldPatch))
        }
        val body = ByteArrayOutputStream().apply { props.store(this, "KArchiver low-space ZIP") }.toByteArray()
        val payload = ByteArrayOutputStream(body.size + 65).apply {
            write(sha256Hex(body).toByteArray(StandardCharsets.US_ASCII))
            write('\n'.code)
            write(body)
        }.toByteArray()
        FileOutputStream(tmpStateFile).use { out ->
            out.write(payload)
            out.flush()
            out.fd.sync()
        }
        moveAtomic(tmpStateFile, stateFile)
        fsyncDir(dir)
    }

    fun loadIntent(): CutIntent? {
        if (!stateFile.exists()) return null
        val bytes = stateFile.readBytes()
        if (bytes.size <= 65 || bytes[64] != '\n'.code.toByte()) {
            throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Invalid journal header")
        }
        val expectedHash = String(bytes, 0, 64, StandardCharsets.US_ASCII)
        val body = bytes.copyOfRange(65, bytes.size)
        if (sha256Hex(body) != expectedHash) {
            throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Journal checksum mismatch")
        }
        val props = Properties().apply { load(ByteArrayInputStream(body)) }
        if (props.getProperty("version") != "1" || props.getProperty("phase") != "CUT_INTENT") {
            throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Unsupported journal version or phase")
        }
        val patch = if (patchFile.isFile) patchFile.readBytes() else
            throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Missing patch file")
        val oldPatch = if (oldPatchFile.isFile) oldPatchFile.readBytes() else
            throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Missing rollback patch file")
        val patchLen = props.getProperty("patchLen")?.toIntOrNull()
            ?: throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Missing patch length")
        if (patch.size != patchLen || oldPatch.size != patchLen) {
            throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Patch size mismatch")
        }
        if (sha256Hex(patch) != props.getProperty("patchSha") ||
            sha256Hex(oldPatch) != props.getProperty("oldPatchSha")
        ) {
            throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Patch checksum mismatch")
        }
        return CutIntent(
            archivePath = props.getProperty("archive") ?: throw corrupt("archive"),
            destDir = props.getProperty("dest") ?: throw corrupt("dest"),
            sourceId = props.getProperty("sourceId") ?: throw corrupt("sourceId"),
            deleteEmptyZip = props.getProperty("deleteEmpty")?.toBooleanStrictOrNull() ?: false,
            boundary = props.getProperty("boundary")?.toLongOrNull() ?: throw corrupt("boundary"),
            oldSize = props.getProperty("oldSize")?.toLongOrNull() ?: throw corrupt("oldSize"),
            newSize = props.getProperty("newSize")?.toLongOrNull() ?: throw corrupt("newSize"),
            oldFileSha = props.getProperty("oldSha") ?: throw corrupt("oldSha"),
            newFileSha = props.getProperty("newSha") ?: throw corrupt("newSha"),
            suffixSha = props.getProperty("suffixSha") ?: throw corrupt("suffixSha"),
            remainingEntries = props.getProperty("remaining")?.toIntOrNull() ?: throw corrupt("remaining"),
            filesDone = props.getProperty("filesDone")?.toIntOrNull() ?: throw corrupt("filesDone"),
            filesTotal = props.getProperty("filesTotal")?.toIntOrNull() ?: throw corrupt("filesTotal"),
            reclaimedBytes = props.getProperty("reclaimed")?.toLongOrNull() ?: throw corrupt("reclaimed"),
            patch = patch,
            oldPatch = oldPatch
        )
    }

    fun clear() {
        runCatching { stateFile.delete() }
        runCatching { patchFile.delete() }
        runCatching { oldPatchFile.delete() }
        runCatching { tmpStateFile.delete() }
        runCatching { fsyncDir(dir) }
    }

    private fun corrupt(field: String) =
        LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Missing journal field: $field")

    private fun writeAtomic(target: File, data: ByteArray) {
        val tmp = File(dir, "${target.name}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(data)
            out.flush()
            out.fd.sync()
        }
        moveAtomic(tmp, target)
    }

    private fun moveAtomic(src: File, dst: File) {
        try {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            if (!src.renameTo(dst)) {
                throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Failed to replace ${dst.name}")
            }
        }
    }
}

internal fun fsyncDir(dir: File) {
    try {
        val fd = Os.open(dir.absolutePath, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
        try {
            Os.fsync(fd)
        } finally {
            Os.close(fd)
        }
    } catch (_: Throwable) {
        // JVM unit tests or filesystems that disallow directory fsync.
    }
}

internal fun sha256Digest(): MessageDigest = MessageDigest.getInstance("SHA-256")

internal fun sha256Hex(bytes: ByteArray): String = sha256Digest().digest(bytes).toHex()

internal fun ByteArray.toHex(): String {
    val chars = CharArray(size * 2)
    val hex = "0123456789abcdef"
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        chars[i * 2] = hex[v ushr 4]
        chars[i * 2 + 1] = hex[v and 0x0F]
    }
    return String(chars)
}
