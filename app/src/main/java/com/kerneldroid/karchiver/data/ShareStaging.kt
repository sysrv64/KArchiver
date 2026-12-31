package com.kerneldroid.karchiver.data

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.nio.file.LinkOption

/** Files copied for an explicit external handoff, never general app staging. */
internal object ShareStaging {
    const val DIRECTORY = "share-out"

    fun root(cache: File): File = File(cache, DIRECTORY)

    private fun verifiedRoot(cache: File): File {
        val expected = File(cache.canonicalFile, DIRECTORY)
        val root = root(cache)
        check(root.canonicalFile == expected && Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            "Invalid share staging directory"
        }
        return expected
    }

    fun createRequest(cache: File): File {
        val root = root(cache)
        if (!root.mkdir() && !root.isDirectory) error("Cannot create share staging directory")
        return Files.createTempDirectory(verifiedRoot(cache).toPath(), "share-").toFile()
    }

    private fun requestFor(cache: File, file: File): File? = runCatching {
        val root = verifiedRoot(cache)
        val parent = root.toPath()
        val canonical = file.canonicalFile.toPath()
        val lexical = file.toPath().toAbsolutePath().normalize()
        val lexicalRoot = root(cache).toPath().toAbsolutePath().normalize()
        val relative = when {
            lexical.startsWith(parent) && lexical != parent -> parent.relativize(lexical)
            lexical.startsWith(lexicalRoot) && lexical != lexicalRoot -> lexicalRoot.relativize(lexical)
            else -> return@runCatching null
        }
        if (relative.nameCount < 2 || canonical == parent || !canonical.startsWith(parent)) return@runCatching null
        val request = File(root, relative.getName(0).toString())
        request.takeIf {
            it.name.startsWith("share-") &&
                canonical.startsWith(it.toPath()) &&
                Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS)
        }
    }.getOrNull()

    fun contains(cache: File, file: File): Boolean = requestFor(cache, file) != null

    /** Delete only a complete request allocated by this object. No arbitrary cache paths. */
    fun discard(cache: File, file: File) {
        requestFor(cache, file)?.let(::deleteSingle)
    }

    fun cleanup(cache: File, cutoffMillis: Long) {
        runCatching {
            verifiedRoot(cache).listFiles()?.forEach { request ->
                if (request.name.startsWith("share-") && request.lastModified() in 1L until cutoffMillis) {
                    deleteSingle(request)
                }
            }
        }
    }
}

/**
 * The provider is deliberately read-only, even if a future caller accidentally
 * sets a write grant. AndroidX provides the canonical root/path check and Android
 * enforces the receiver's per-URI grant before entering these methods.
 */
class ReadOnlyShareProvider : FileProvider() {
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Share provider is read-only")
        val pfd = super.openFile(uri, mode) ?: throw FileNotFoundException("File unavailable")
        try {
            if (!OsConstants.S_ISREG(Os.fstat(pfd.fileDescriptor).st_mode)) {
                throw FileNotFoundException("Only regular files may be shared")
            }
            return pfd
        } catch (e: Exception) {
            pfd.close()
            throw e
        }
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        throw SecurityException("Share provider is read-only")
    }
}

/** Incoming files may be explicitly shared again, but arbitrary app cache may not. */
internal fun canStageForExternal(context: Context, file: File): Boolean {
    if (!IncomingUriResolver.isInsideProtectedDataDir(file, context)) return true
    if (ShareStaging.contains(context.cacheDir, file)) return true
    return runCatching {
        val root = File(context.cacheDir.canonicalFile, "incoming")
        val actual = File(context.cacheDir, "incoming")
        val candidate = file.canonicalFile.toPath()
        actual.canonicalFile == root && Files.isDirectory(actual.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            candidate != root.toPath() && candidate.startsWith(root.toPath())
    }.getOrDefault(false)
}
