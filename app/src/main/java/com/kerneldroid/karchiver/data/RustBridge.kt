package com.kerneldroid.karchiver.data

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

object RustBridge {
    const val CODE_OK: Int = 0
    const val CODE_CANCELLED: Int = 2

    @Volatile
    private var loaded: Boolean? = null

    fun isLoaded(): Boolean {
        loaded?.let { return it }
        val result = try { System.loadLibrary("karchiver_rs"); true } catch (_: Throwable) { false }
        loaded = result
        return result
    }

    @JvmStatic external fun setLogFile(path: String)
    @JvmStatic external fun compress(taskId: Long, srcPaths: Array<String>, destPath: String, level: Int): Int
    @JvmStatic external fun compressWithPasswordOptions(taskId: Long, srcPaths: Array<String>, destPath: String, level: Int, password: ByteArray, encryptHeader: Boolean): Int
    @JvmStatic external fun compressWithFullOptions(taskId: Long, srcPaths: Array<String>, destPath: String, level: Int, password: ByteArray, encryptHeader: Boolean, splitSizeBytes: Long): Int
    @JvmStatic external fun extract(taskId: Long, archivePath: String, destDir: String): Int
    @JvmStatic external fun extractWithPassword(taskId: Long, archivePath: String, destDir: String, password: ByteArray): Int
    @JvmStatic external fun extractWithLimits(archivePath: String, destDir: String, password: ByteArray, taskId: Long, relaxLimits: Boolean): Int
    @JvmStatic external fun extractFiltered(taskId: Long, archivePath: String, destDir: String, names: Array<String>): Int
    @JvmStatic external fun extractFilteredWithPassword(taskId: Long, archivePath: String, destDir: String, names: Array<String>, password: ByteArray): Int
    @JvmStatic external fun extractFilteredWithLimits(taskId: Long, archivePath: String, destDir: String, names: Array<String>, password: ByteArray, relaxLimits: Boolean): Int
    @JvmStatic external fun listArchiveDetailed(archivePath: String): String
    @JvmStatic external fun listArchiveDetailedWithPassword(archivePath: String, password: ByteArray): String
    @JvmStatic external fun testArchive(taskId: Long, archivePath: String): String
    @JvmStatic external fun testArchiveWithPassword(taskId: Long, archivePath: String, password: ByteArray): String
    @JvmStatic external fun extractFd(taskId: Long, fd: Int, destDir: String, nameHint: String): Int
    @JvmStatic external fun extractWithPasswordFd(taskId: Long, fd: Int, destDir: String, password: ByteArray, nameHint: String): Int
    @JvmStatic external fun listArchiveDetailedFd(fd: Int, nameHint: String): String
    @JvmStatic external fun listArchiveDetailedWithPasswordFd(fd: Int, password: ByteArray, nameHint: String): String
    @JvmStatic external fun testArchiveFd(taskId: Long, fd: Int, nameHint: String): String
    @JvmStatic external fun testArchiveWithPasswordFd(taskId: Long, fd: Int, password: ByteArray, nameHint: String): String
    @JvmStatic external fun searchArchiveContent(archivePath: String, needle: String, caseSensitive: Boolean, maxBytes: Long, password: ByteArray): String
    @JvmStatic external fun searchArchiveContentFd(fd: Int, needle: String, caseSensitive: Boolean, maxBytes: Long, password: ByteArray, nameHint: String): String
    @JvmStatic external fun deleteArchiveEntries(archivePath: String, names: Array<String>)
    @JvmStatic external fun deleteArchiveEntriesWithPassword(archivePath: String, names: Array<String>, password: ByteArray)
    @JvmStatic external fun deleteArchiveEntriesWithTask(taskId: Long, archivePath: String, names: Array<String>, password: ByteArray)
    @JvmStatic external fun renameArchiveEntry(archivePath: String, from: String, to: String)
    @JvmStatic external fun renameArchiveEntryWithPassword(archivePath: String, from: String, to: String, password: ByteArray)
    @JvmStatic external fun renameArchiveEntryWithTask(taskId: Long, archivePath: String, from: String, to: String, password: ByteArray)
    @JvmStatic external fun addFilesToArchive(archivePath: String, srcPaths: Array<String>, destDir: String)
    @JvmStatic external fun addFilesToArchiveWithPassword(archivePath: String, srcPaths: Array<String>, destDir: String, password: ByteArray)
    @JvmStatic external fun addFilesToArchiveWithTask(taskId: Long, archivePath: String, srcPaths: Array<String>, destDir: String, password: ByteArray)
    @JvmStatic external fun setArchiveEntryMeta(archivePath: String, name: String, modifiedMillis: Long, mode: Int, password: ByteArray)
    @JvmStatic external fun setArchiveEntryMetaWithTask(taskId: Long, archivePath: String, name: String, modifiedMillis: Long, mode: Int, password: ByteArray)
    @JvmStatic external fun getTaskProgress(taskId: Long): LongArray
    @JvmStatic external fun cancelTask(taskId: Long)
}

internal inline fun <T> withWipedPassword(password: String, block: (ByteArray) -> T): T {
    val bytes = password.toByteArray(Charsets.UTF_8)
    try { return block(bytes) } finally { bytes.fill(0) }
}

internal inline fun <T> withWipedPasswordSource(
    password: String?,
    passwordChars: CharArray?,
    block: (ByteArray) -> T
): T {
    if (passwordChars != null) {
        val bb = Charsets.UTF_8.encode(java.nio.CharBuffer.wrap(passwordChars))
        val bytes = ByteArray(bb.remaining())
        bb.get(bytes)
        if (bb.hasArray()) bb.array().fill(0)
        try { return block(bytes) } finally { bytes.fill(0) }
    }
    return withWipedPassword(password.orEmpty(), block)
}

internal fun safeArchiveEntryTarget(root: File, rawName: String): File {
    require(rawName.isNotEmpty()) { "Archive entry has an empty name" }
    val normalized = rawName.replace('\\', '/')
    require(!normalized.contains('\u0000')) { "Archive entry name contains a NUL byte" }
    require(!normalized.startsWith("/")) { "Archive entry has an absolute path" }
    require(!(normalized.length >= 2 && normalized[0].isLetter() && normalized[1] == ':')) {
        "Archive entry name has a drive letter"
    }
    val parts = normalized.split('/').filter { it.isNotEmpty() && it != "." }
    require(parts.isNotEmpty()) { "Archive entry name resolves to nothing" }
    require(parts.none { it == ".." }) { "Archive entry escapes the destination" }
    val rootCanonical = root.canonicalFile
    val target = File(rootCanonical, parts.joinToString("/")).canonicalFile
    require(target.path.startsWith(rootCanonical.path + File.separator)) {
        "Archive entry escapes the destination"
    }
    return target
}

internal fun rejectSymlinkAncestors(root: File, target: File) {
    val rootPath = root.canonicalFile.toPath()
    var cur: java.nio.file.Path? = target.toPath()
    while (cur != null && cur != rootPath) {
        if (Files.exists(cur, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(cur)) {
            error("Archive entry traverses a symbolic link")
        }
        cur = cur.parent
    }
}
