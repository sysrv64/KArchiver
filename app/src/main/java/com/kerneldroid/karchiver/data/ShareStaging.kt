package com.kerneldroid.karchiver.data

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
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

    /** The caller has allocated a fresh private share request. No grants or
     * previous file contents are accepted for a new isolated handoff. */
    fun requireEmptyRequest(cache: File, request: File) {
        val root = verifiedRoot(cache)
        check(request.name.startsWith("share-") && request.canonicalFile == request.absoluteFile &&
            request.parentFile?.canonicalFile == root &&
            Files.isDirectory(request.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            request.list()?.isEmpty() == true) { "Invalid empty share request" }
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
 * Android enforces the caller's URI grant; the provider also checks it before
 * admitting a foreign caller. Only exact file READ grants are issued by the
 * app. Revalidate path scope on every data or metadata operation, not just
 * when creating the URI, and do not ask FileProvider to reopen a checked path.
 */
class ReadOnlyShareProvider : FileProvider() {
    private fun admitted(uri: Uri): ShareProviderAdmission.Source {
        val ctx = checkNotNull(context)
        val caller = Binder.getCallingUid()
        if (caller != Process.myUid() && ctx.checkUriPermission(
                uri, Binder.getCallingPid(), caller, Intent.FLAG_GRANT_READ_URI_PERMISSION
            ) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Share requires a read URI grant")
        }
        return ShareProviderAdmission.resolve(ctx, uri)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Share provider is read-only")
        return admitted(uri).open()
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val source = admitted(uri)
        // Preserve FileProvider's OpenableColumns behavior, but read metadata
        // from the same verified regular descriptor used to establish access.
        val size = source.open().use { Os.fstat(it.fileDescriptor).st_size }
        val columns = ArrayList<String>()
        val values = ArrayList<Any>()
        for (column in projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)) {
            when (column) {
                OpenableColumns.DISPLAY_NAME -> {
                    columns.add(column)
                    values.add(uri.getQueryParameter("displayName") ?: source.file.name)
                }
                OpenableColumns.SIZE -> {
                    columns.add(column)
                    values.add(size)
                }
            }
        }
        return MatrixCursor(columns.toTypedArray(), 1).apply { addRow(values) }
    }

    // A resolver may ask for MIME before granting access. Return only a type
    // inferred from the URI's already visible extension, without filesystem I/O.
    override fun getType(uri: Uri): String {
        val extension = runCatching {
            ShareProviderAdmission.route(uri, "${checkNotNull(context).packageName}.provider")
                .parts.last().substringAfterLast('.', missingDelimiterValue = "")
        }.getOrDefault("")
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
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
