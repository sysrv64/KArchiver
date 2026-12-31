package com.kerneldroid.karchiver.data

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import androidx.core.content.FileProvider
import com.kerneldroid.karchiver.data.elevation.isAndroidDataOrObbPath
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import kotlinx.coroutines.CancellationException

fun safeFileProviderUri(context: Context, file: File): Uri {
    if (IncomingUriResolver.isInsideProtectedDataDir(file, context) &&
        !ShareStaging.contains(context.cacheDir, file)
    ) throw SecurityException("Refusing to expose private app data")
    if (isAndroidDataOrObbPath(file.canonicalPath) && !isOwnAppExternalDataPath(file.canonicalPath, context.packageName)) {
        throw SecurityException("Protected external storage requires staging")
    }
    if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) || !file.canRead()) {
        throw SecurityException("Only readable regular files may be shared")
    }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
    val admitted = ShareProviderAdmission.resolve(context, uri)
    if (admitted.file != file.canonicalFile) throw SecurityException("Share path changed")
    return uri
}

object IncomingUriResolver {

    internal const val MAX_CACHE_COPY_BYTES: Long = 4L * 1024L * 1024L * 1024L

    fun resolve(context: Context, uri: Uri): File? {
        return when (uri.scheme?.lowercase()) {
            "file" -> uri.path?.let { File(it) }?.takeIf {
                it.exists() && !isInsideProtectedDataDir(it, context) && opensAsRegularFile(it)
            }
            "content" -> {
                val resolved = resolveContentPath(context, uri)
                when {
                    resolved != null && isInsideProtectedDataDir(resolved, context) -> null
                    // A provider's descriptor may name a file that the app UID
                    // can stat but cannot open. Keep the granted URI route and
                    // its bounded private copy rather than an unusable path.
                    resolved != null && opensAsRegularFile(resolved) -> resolved
                    else -> copyToCache(context, uri)
                }
            }
            else -> null
        }
    }

    internal fun isInsideProtectedDataDir(
        file: File,
        context: Context
    ): Boolean {
        if (isInsideAppDataDir(file, context.dataDir)) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val deviceProtectedDataDir = runCatching {
                context.createDeviceProtectedStorageContext().dataDir
            }.getOrNull()
            if (isInsideAppDataDir(file, deviceProtectedDataDir)) return true
        }
        return false
    }

    /** A path is acceptable only if the app can independently open the same regular file. */
    private fun opensAsRegularFile(file: File, expected: StructStat? = null): Boolean = runCatching {
        val named = Os.lstat(file.absolutePath)
        if (!OsConstants.S_ISREG(named.st_mode)) return@runCatching false
        val fd = Os.open(
            file.absolutePath, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK, 0
        )
        try {
            val opened = Os.fstat(fd)
            OsConstants.S_ISREG(opened.st_mode) &&
                named.st_dev == opened.st_dev && named.st_ino == opened.st_ino &&
                (expected == null || (expected.st_dev == opened.st_dev && expected.st_ino == opened.st_ino))
        } finally {
            Os.close(fd)
        }
    }.getOrDefault(false)

    internal fun isInsideAppDataDir(file: File, dataDir: File?): Boolean {
        if (dataDir == null) return false
        return try {
            val root = dataDir.canonicalFile.toPath()
            file.canonicalFile.toPath().startsWith(root)
        } catch (_: Exception) {
            true
        }
    }

    /**
     * Provider metadata and URI path components are only hints. A content
     * grant authorizes the descriptor's bytes, not an unrelated local path.
     * Keep the descriptor open until the candidate's device/inode is checked.
     * When identity cannot be established (pipes, virtual documents, mount
     * aliases), use the existing bounded private stream-copy route instead.
     */
    internal fun resolveContentPath(context: Context, uri: Uri): File? = runCatching {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            val granted = Os.fstat(pfd.fileDescriptor)
            if (!OsConstants.S_ISREG(granted.st_mode)) return@use null
            val fdPath = "/proc/self/fd/${pfd.fd}"
            val target = runCatching { Os.readlink(fdPath) }.getOrNull()
            val candidates = sequence {
                if (target != null && !target.endsWith(" (deleted)")) {
                    normalizeRealPath(target)?.let { yield(it) }
                }
                resolveDocumentUri(context, uri)?.let { yield(it) }
                resolveMediaDataColumn(context.contentResolver, uri, null, null)?.let { yield(it) }
                resolveFileProviderPath(context, uri)?.let { yield(it) }
            }
            candidates.firstOrNull { opensAsRegularFile(it, granted) }
        }
    }.getOrNull()

    internal fun normalizeRealPath(
        rawPath: String,
        primaryRoot: String = Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
    ): File? {
        val cleaned = rawPath.removeSuffix(" (deleted)").trim()
        if (cleaned.isEmpty() || !cleaned.startsWith("/")) return null
        if (cleaned.startsWith("/proc/") || cleaned.startsWith("/dev/") || cleaned.startsWith("pipe:") || cleaned.startsWith("socket:")) {
            return null
        }
        val emulatedMountRegex = Regex("^/mnt/(?:user/\\d+|pass_through/\\d+|installer/\\d+|runtime/(?:write|read|default))/emulated/\\d+/(.*)$")
        val dataMediaRegex = Regex("^/data/media/\\d+/(.*)$")
        val storageEmulatedRegex = Regex("^/storage/emulated/\\d+/(.*)$")
        val userMountRegex = Regex("^/mnt/(?:user|pass_through)/\\d+/(.*)$")
        val emulatedMatch = emulatedMountRegex.matchEntire(cleaned)
        val dataMediaMatch = dataMediaRegex.matchEntire(cleaned)
        val storageEmulatedMatch = storageEmulatedRegex.matchEntire(cleaned)
        val userMountMatch = userMountRegex.matchEntire(cleaned)
        val mapped = when {
            emulatedMatch != null ->
                primaryRoot + "/" + emulatedMatch.groupValues[1]
            dataMediaMatch != null ->
                primaryRoot + "/" + dataMediaMatch.groupValues[1]
            storageEmulatedMatch != null && !File(cleaned).exists() ->
                primaryRoot + "/" + storageEmulatedMatch.groupValues[1]
            cleaned.startsWith("/mnt/media_rw/") ->
                "/storage/" + cleaned.removePrefix("/mnt/media_rw/")
            cleaned.startsWith("/mnt/runtime/write/") ->
                "/storage/" + cleaned.removePrefix("/mnt/runtime/write/")
            cleaned.startsWith("/mnt/runtime/read/") ->
                "/storage/" + cleaned.removePrefix("/mnt/runtime/read/")
            cleaned.startsWith("/mnt/runtime/default/") ->
                "/storage/" + cleaned.removePrefix("/mnt/runtime/default/")
            userMountMatch != null ->
                "/storage/" + userMountMatch.groupValues[1]
            else -> cleaned
        }
        val candidate = File(mapped)
        if (candidate.exists()) return candidate
        val original = File(cleaned)
        return if (original.exists()) original else candidate
    }

    internal fun resolveDocumentUri(context: Context, uri: Uri): File? = runCatching {
        val authority = uri.authority ?: return null
        val docId = when {
            DocumentsContract.isDocumentUri(context, uri) -> DocumentsContract.getDocumentId(uri)
            else -> runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
        } ?: return null

        when (authority) {
            "com.android.externalstorage.documents" -> {
                val parts = docId.split(":", limit = 2)
                if (parts.size != 2) return null
                val type = parts[0]
                val rel = parts[1].trimStart('/')
                if (type.isBlank() || type.contains('/') || type.contains('\\') || type == "." || type == "..") {
                    return null
                }
                if (rel.split('/', '\\').any { it == ".." }) return null
                val root = when {
                    type.equals("primary", ignoreCase = true) -> Environment.getExternalStorageDirectory()
                    type.equals("home", ignoreCase = true) -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
                    else -> File("/storage", type)
                }
                val candidate = File(root, rel)
                val canonRoot = runCatching { root.canonicalFile }.getOrElse { root.absoluteFile }
                val canonCand = runCatching { candidate.canonicalFile }.getOrElse { candidate.absoluteFile }
                val rootPath = canonRoot.path.trimEnd('/')
                if (canonCand.path != rootPath && !canonCand.path.startsWith("$rootPath/")) return null
                candidate.takeIf { it.isFile }
            }
            "com.android.providers.downloads.documents" -> {
                if (docId.startsWith("raw:")) {
                    return resolveDownloadsRawPath(docId)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && (docId.startsWith("msf:") || docId.startsWith("msd:"))) {
                    val mediaId = docId.substringAfter(':').toLongOrNull()
                    if (mediaId != null) {
                        val downloadsUri = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL)
                        val itemUri = ContentUris.withAppendedId(downloadsUri, mediaId)
                        resolveMediaDataColumn(context.contentResolver, itemUri, null, null)?.let { return it }
                    }
                }
                val numericId = docId.toLongOrNull()
                if (numericId != null) {
                    val prefixes = listOf(
                        "content://downloads/public_downloads",
                        "content://downloads/my_downloads",
                        "content://downloads/all_downloads"
                    )
                    for (prefix in prefixes) {
                        val contentUri = ContentUris.withAppendedId(Uri.parse(prefix), numericId)
                        resolveMediaDataColumn(context.contentResolver, contentUri, null, null)?.let { return it }
                    }
                }
                val displayName = queryDisplayName(context.contentResolver, uri)
                val expectedSize = querySize(context.contentResolver, uri)
                resolveDownloadsFallbackFile(
                    displayName = displayName,
                    expectedSize = expectedSize,
                    downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                )?.let { return it }
                null
            }
            "com.android.providers.media.documents" -> {
                val parts = docId.split(":", limit = 2)
                if (parts.size != 2) return null
                val type = parts[0].lowercase()
                val id = parts[1]
                val contentUri: Uri = when (type) {
                    "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    "audio" -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                    "document", "file" -> MediaStore.Files.getContentUri("external")
                    else -> MediaStore.Files.getContentUri("external")
                }
                resolveMediaDataColumn(
                    context.contentResolver,
                    contentUri,
                    "_id=?",
                    arrayOf(id)
                )
            }
            else -> null
        }
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun resolveMediaDataColumn(
        resolver: ContentResolver,
        uri: Uri,
        selection: String?,
        selectionArgs: Array<String>?
    ): File? = runCatching {
        val projection = arrayOf(
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.DISPLAY_NAME
        )
        resolver.query(uri, projection, selection, selectionArgs, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return null
            val dataIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
            if (dataIdx >= 0) {
                val dataPath = runCatching { cursor.getString(dataIdx) }.getOrNull()
                if (!dataPath.isNullOrBlank()) {
                    normalizeRealPath(dataPath)?.takeIf { it.isFile }?.let { return it }
                }
            }
            val relIdx = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            val rel = if (relIdx >= 0) runCatching { cursor.getString(relIdx) }.getOrNull() else null
            val name = if (nameIdx >= 0) runCatching { cursor.getString(nameIdx) }.getOrNull() else null
            if (!rel.isNullOrBlank() && !name.isNullOrBlank()) {
                val file = File(Environment.getExternalStorageDirectory(), "$rel/$name")
                if (file.isFile) return file
            }
            null
        }
    }.getOrNull()

    private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+$")

    private fun resolveAuthorityPackage(context: Context, authority: String?): String? {
        if (authority.isNullOrBlank()) return null
        val resolved = runCatching {
            context.packageManager.resolveContentProvider(authority, 0)?.packageName
        }.getOrNull()
        if (!resolved.isNullOrBlank()) return resolved
        val stripped = authority
            .removeSuffix(".fileprovider")
            .removeSuffix(".file_provider")
            .removeSuffix(".provider")
        return stripped.takeIf { PACKAGE_NAME_REGEX.matches(it) }
    }

    internal fun resolveFileProviderPath(context: Context, uri: Uri): File? = runCatching {
        val rawPath = uri.path ?: return null
        resolveFileProviderPathFromRaw(
            rawPath = rawPath,
            authorityPackage = resolveAuthorityPackage(context, uri.authority),
            externalRoot = Environment.getExternalStorageDirectory(),
            downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        )
    }.getOrNull()

    internal fun resolveFileProviderPathFromRaw(
        rawPath: String,
        authorityPackage: String?,
        externalRoot: File,
        downloadsDir: File
    ): File? {
        if (rawPath.split('/').any { it == ".." }) return null
        val candidates = ArrayList<File>()

        if (rawPath.startsWith("/storage/") || rawPath.startsWith("/sdcard/")) {
            candidates.add(File(rawPath))
        }

        val strippedLeading = rawPath.trimStart('/')
        val slashIdx = strippedLeading.indexOf('/')
        if (slashIdx > 0) {
            val prefix = strippedLeading.substring(0, slashIdx).lowercase()
            val tail = strippedLeading.substring(slashIdx + 1)
            when (prefix) {
                "root", "root_path", "root-path" -> candidates.add(File("/$tail"))
                "external", "external_path", "external-path", "my_external", "sdcard", "storage" -> {
                    candidates.add(File(externalRoot, tail))
                    candidates.add(File("/$tail"))
                }
                "external_files", "external-files-path" -> {
                    if (authorityPackage != null) {
                        candidates.add(File(externalRoot, "Android/data/$authorityPackage/files/$tail"))
                    }
                }
                "downloads", "download" -> {
                    candidates.add(File(downloadsDir, tail))
                    candidates.add(File(externalRoot, "Download/$tail"))
                }
            }
        }
        for (candidate in candidates) {
            if (candidate.isFile) return candidate
        }
        return null
    }

    internal fun resolveDownloadsRawPath(docId: String): File? {
        if (!docId.startsWith("raw:")) return null
        val raw = docId.removePrefix("raw:")
        if (raw.isEmpty() || !raw.startsWith('/') || raw.split('/', '\\').any { it == ".." }) {
            return null
        }
        return File(raw).takeIf { it.isFile }
    }

    internal fun resolveDownloadsFallbackFile(
        displayName: String?,
        expectedSize: Long?,
        downloadsDir: File
    ): File? {
        if (displayName.isNullOrBlank()) return null
        val trimmed = displayName.trim()
        val safeName = sanitizeIncomingFileName(trimmed)
        if (safeName != trimmed) return null
        val candidate = File(downloadsDir, safeName)
        val downloadsCanon = runCatching { downloadsDir.canonicalFile }.getOrElse { downloadsDir.absoluteFile }
        val candidateCanon = runCatching { candidate.canonicalFile }.getOrElse { candidate.absoluteFile }
        if (candidateCanon.parentFile != downloadsCanon) return null
        if (!candidate.isFile) return null
        if (expectedSize != null && expectedSize >= 0L && candidate.length() != expectedSize) return null
        return candidate
    }

    private fun copyToCache(context: Context, uri: Uri): File? = runCatching {
        val resolver = context.contentResolver
        val safeName = sanitizeIncomingFileName(queryDisplayName(resolver, uri) ?: uri.lastPathSegment)
        val size = querySize(resolver, uri)
        val root = File(context.cacheDir, "incoming").apply { mkdirs() }
        val cap = stagingBudget(root).coerceAtMost(MAX_CACHE_COPY_BYTES)
        if (size != null && size > cap) return null
        val dir = Files.createTempDirectory(root.toPath(), "open-").toFile()
        val out = File(dir, safeName)
        var ready = false
        try {
            ready = resolver.openInputStream(uri)?.use { input ->
                copyStreamWithLimit(input, out, cap, size)
            } ?: false
            out.takeIf { ready }
        } finally {
            if (!ready) runCatching { deleteSingle(dir) }
        }
    }.getOrNull()

    internal fun stagingBudget(dir: File): Long {
        val available = dir.usableSpace
        // Some storage implementations cannot report available bytes. Keep a
        // finite ceiling in that case, and retain 16 MiB for normal app I/O.
        return if (available <= 0L) MAX_CACHE_COPY_BYTES
            else (available - 16L * 1024L * 1024L).coerceAtLeast(0L)
    }

    internal fun sanitizeIncomingFileName(rawName: String?): String {
        val tail = rawName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            .orEmpty()
        val cleaned = buildString(tail.length) {
            for (ch in tail) {
                if (ch == '/' || ch == '\\' || ch.code < 0x20 || ch.code == 0x7F) continue
                append(ch)
            }
        }.trim()
        if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") {
            return "incoming-${System.currentTimeMillis()}"
        }
        // Keep the suffix without cutting a supplementary character or
        // exceeding the local 255-byte component limit on multilingual names.
        var start = cleaned.length
        var bytes = 0
        while (start > 0) {
            val codePoint = cleaned.codePointBefore(start)
            val prev = start - Character.charCount(codePoint)
            val width = when {
                codePoint <= 0x7f -> 1
                codePoint <= 0x7ff -> 2
                codePoint <= 0xffff -> 3
                else -> 4
            }
            if (bytes + width > 255 || cleaned.length - prev > 200) break
            bytes += width
            start = prev
        }
        return cleaned.substring(start)
    }

    internal fun copyStreamWithLimit(
        input: InputStream,
        out: File,
        maxBytes: Long = MAX_CACHE_COPY_BYTES,
        expectedBytes: Long? = null,
        isCancelled: () -> Boolean = { false }
    ): Boolean {
        var created = false
        var ready = false
        return try {
            checkTransferActive(isCancelled)
            Files.newOutputStream(out.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { stream ->
                created = true
                transferStream(input, stream, isCancelled, expectedBytes, maxBytes = maxBytes)
            }
            checkTransferActive(isCancelled)
            ready = true
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        } finally {
            if (created && !ready) runCatching { out.delete() }
        }
    }

    internal fun queryDisplayName(resolver: ContentResolver, uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
        }
    }.getOrNull()

    internal fun querySize(resolver: ContentResolver, uri: Uri): Long? = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (index >= 0 && cursor.moveToFirst() && !cursor.isNull(index)) {
                cursor.getLong(index).takeIf { it >= 0L }
            } else {
                null
            }
        }
    }.getOrNull()
}
