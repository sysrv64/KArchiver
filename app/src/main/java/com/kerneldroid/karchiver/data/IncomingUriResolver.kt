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
import java.io.File
import java.io.InputStream
import java.util.UUID

object IncomingUriResolver {

    internal const val MAX_CACHE_COPY_BYTES: Long = 4L * 1024L * 1024L * 1024L

    fun resolve(context: Context, uri: Uri): File? {
        val dataDir = context.dataDir
        return when (uri.scheme?.lowercase()) {
            "file" -> uri.path?.let { File(it) }?.takeIf {
                it.exists() && !isInsideAppDataDir(it, dataDir)
            }
            "content" -> {
                val resolved = resolveContentPath(context, uri)
                if (resolved != null) {
                    if (isInsideAppDataDir(resolved, dataDir)) null else resolved
                } else {
                    copyToCache(context, uri)
                }
            }
            else -> null
        }
    }

    internal fun isInsideAppDataDir(
        file: File,
        dataDir: File?,
        allowedSubdir: File? = null
    ): Boolean {
        if (dataDir == null) return false
        val canonData = runCatching { dataDir.canonicalFile }.getOrElse { dataDir.absoluteFile }
        val canonFile = runCatching { file.canonicalFile }.getOrElse { file.absoluteFile }
        val dataPath = canonData.path.trimEnd('/')
        val filePath = canonFile.path
        val inData = filePath == dataPath || filePath.startsWith("$dataPath/")
        if (!inData) return false
        if (allowedSubdir != null) {
            val canonAllowed = runCatching { allowedSubdir.canonicalFile }.getOrElse { allowedSubdir.absoluteFile }
            val allowedPath = canonAllowed.path.trimEnd('/')
            if (filePath.startsWith("$allowedPath/")) return false
        }
        return true
    }

    internal fun resolveContentPath(context: Context, uri: Uri): File? {
        resolveViaProcFd(context.contentResolver, uri)?.let { return it }
        resolveDocumentUri(context, uri)?.let { return it }
        resolveMediaDataColumn(context.contentResolver, uri, null, null)?.let { return it }
        resolveFileProviderPath(context, uri)?.let { return it }
        return null
    }

    internal fun resolveViaProcFd(resolver: ContentResolver, uri: Uri): File? = runCatching {
        resolver.openFileDescriptor(uri, "r")?.use { pfd ->
            val fdPath = "/proc/self/fd/${pfd.fd}"
            val target = runCatching { Os.readlink(fdPath) }.getOrNull()
                ?: runCatching { File(fdPath).canonicalPath }.getOrNull()
                ?: return@use null
            normalizeRealPath(target)?.takeIf { it.isFile }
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
                    return File(docId.removePrefix("raw:")).takeIf { it.isFile }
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
        val rawName = queryDisplayName(context.contentResolver, uri)
            ?: uri.lastPathSegment
        val safeName = sanitizeIncomingFileName(rawName)
        val dir = File(File(context.cacheDir, "incoming"), UUID.randomUUID().toString()).apply { mkdirs() }
        val out = File(dir, safeName)
        val ok = context.contentResolver.openInputStream(uri)?.use { input ->
            copyStreamWithLimit(input, out, MAX_CACHE_COPY_BYTES)
        } ?: false
        if (!ok) {
            runCatching { deleteSingle(dir) }
            return null
        }
        out
    }.getOrNull()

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
        return if (cleaned.length > 200) cleaned.takeLast(200) else cleaned
    }

    internal fun copyStreamWithLimit(
        input: InputStream,
        out: File,
        maxBytes: Long = MAX_CACHE_COPY_BYTES
    ): Boolean {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        return try {
            out.outputStream().use { output ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) {
                        output.close()
                        runCatching { out.delete() }
                        return false
                    }
                    output.write(buffer, 0, n)
                }
            }
            true
        } catch (_: Exception) {
            runCatching { out.delete() }
            false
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
