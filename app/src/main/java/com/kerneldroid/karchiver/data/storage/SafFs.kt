package com.kerneldroid.karchiver.data.storage

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import com.kerneldroid.karchiver.data.log.KLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID
import com.kerneldroid.karchiver.data.deleteSingle

object SafFs {

    private const val TAG = "SafFs"

    data class SafEntry(
        val name: String,
        val isDir: Boolean,
        val size: Long,
        val modified: Long
    )

    private val projection = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED
    )

    private data class ChildHit(
        val docId: String,
        val mime: String?,
        val displayName: String? = null
    )

    private class DirectLookup(val hit: ChildHit?)

    private fun isGuessable(treeUri: Uri): Boolean {
        return try {
            treeUri.authority == SafGrants.EXTERNAL_STORAGE_AUTHORITY
        } catch (_: Exception) {
            false
        }
    }

    private fun appendSegment(docId: String, segment: String): String? {
        val idx = docId.indexOf(':')
        if (idx <= 0) return null
        val rel = docId.substring(idx + 1)
        return if (rel.isEmpty()) {
            docId.substring(0, idx) + ":" + segment
        } else {
            docId + "/" + segment
        }
    }

    private fun directLookupChild(
        context: Context,
        treeUri: Uri,
        parentDocId: String,
        name: String
    ): DirectLookup? {
        if (!isGuessable(treeUri)) return null
        val childId = try {
            appendSegment(parentDocId, name)
        } catch (_: Exception) {
            null
        } ?: return null
        if (childId.contains("..")) return null
        return try {
            val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
            context.contentResolver.query(
                uri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE
                ),
                null,
                null,
                null
            )?.use { c ->
                if (!c.moveToFirst()) {
                    DirectLookup(null)
                } else {
                    val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val resolvedId = if (idIdx >= 0) {
                        try {
                            c.getString(idIdx)?.takeIf { it.isNotEmpty() }
                        } catch (_: Exception) {
                            null
                        }
                    } else {
                        null
                    } ?: childId
                    val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val displayName = if (nameIdx >= 0) {
                        try {
                            c.getString(nameIdx)
                        } catch (_: Exception) {
                            null
                        }
                    } else {
                        null
                    }
                    val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val mime = if (mimeIdx >= 0) {
                        try {
                            c.getString(mimeIdx)
                        } catch (_: Exception) {
                            null
                        }
                    } else {
                        null
                    }
                    DirectLookup(ChildHit(resolvedId, mime, displayName))
                }
            } ?: DirectLookup(null)
        } catch (fnf: java.io.FileNotFoundException) {
            DirectLookup(null)
        } catch (_: Throwable) {
            null
        }
    }

    // The caller owns the returned descriptor.
    @SuppressLint("Recycle")
    suspend fun openReadPfd(context: Context, treeUri: Uri, rel: String): android.os.ParcelFileDescriptor? =
        withContext(Dispatchers.IO) {
            try {
                val docUri = resolveUri(context, treeUri, rel) ?: return@withContext null
                context.contentResolver.openFileDescriptor(docUri, "r")
            } catch (_: Throwable) {
                null
            }
        }

    suspend fun listEntries(context: Context, treeUri: Uri, rel: String): List<SafEntry>? =
        withContext(Dispatchers.IO) {
            try {
                val dirUri = resolveUri(context, treeUri, rel) ?: return@withContext null
                val dirMime = getMime(context, dirUri)
                if (dirMime != null && dirMime != DocumentsContract.Document.MIME_TYPE_DIR) {
                    return@withContext null
                }
                val docId = try {
                    DocumentsContract.getDocumentId(dirUri)
                } catch (_: Exception) {
                    return@withContext null
                }
                val childrenUri =
                    DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
                context.contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
                    val nameIdx =
                        c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIdx =
                        c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val sizeIdx =
                        c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    val modIdx =
                        c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    if (nameIdx < 0) return@withContext null
                    val out = ArrayList<SafEntry>()
                    while (c.moveToNext()) {
                        try {
                            val name = c.getString(nameIdx) ?: continue
                            if (!isSafeDocumentName(name)) return@withContext null
                            val mime = if (mimeIdx >= 0) {
                                try {
                                    c.getString(mimeIdx)
                                } catch (_: Exception) {
                                    null
                                }
                            } else {
                                null
                            }
                            val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                            val size = if (isDir || sizeIdx < 0) {
                                0L
                            } else {
                                try {
                                    c.getLong(sizeIdx)
                                } catch (_: Exception) {
                                    0L
                                }
                            }
                            val modified = if (modIdx < 0) {
                                0L
                            } else {
                                try {
                                    c.getLong(modIdx)
                                } catch (_: Exception) {
                                    0L
                                }
                            }
                            out.add(SafEntry(name, isDir, size, modified))
                        } catch (_: Exception) {
                        }
                    }
                    out
                } ?: return@withContext null
            } catch (_: Exception) {
                null
            }
        }

    suspend fun makeDirs(context: Context, treeUri: Uri, rel: String): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val treeDocId = try {
                    DocumentsContract.getTreeDocumentId(treeUri)
                } catch (_: Exception) {
                    return@withContext false
                }
                var parentDocId = treeDocId
                var parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
                val clean = rel.trim('/')
                if (clean.isEmpty()) {
                    return@withContext resolveUri(context, treeUri, rel) != null
                }
                for (segment in clean.split('/')) {
                    if (segment.isEmpty() || segment == ".") continue
                    if (!isSafeDocumentName(segment)) return@withContext false
                    val hit = lookupChild(context, treeUri, parentDocId, segment)
                    if (hit == null) {
                        val created = try {
                            DocumentsContract.createDocument(
                                context.contentResolver,
                                parentUri,
                                DocumentsContract.Document.MIME_TYPE_DIR,
                                segment
                            )
                        } catch (_: Exception) {
                            null
                        } ?: return@withContext false
                        val newId = try {
                            DocumentsContract.getDocumentId(created)
                        } catch (_: Exception) {
                            return@withContext false
                        }
                        parentDocId = newId
                        parentUri =
                            DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
                    } else {
                        val mime = hit.mime ?: getMime(
                            context,
                            DocumentsContract.buildDocumentUriUsingTree(treeUri, hit.docId)
                        )
                        if (mime != DocumentsContract.Document.MIME_TYPE_DIR) {
                            return@withContext false
                        }
                        parentDocId = hit.docId
                        parentUri =
                            DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
                    }
                }
                true
            } catch (_: Exception) {
                false
            }
        }

    suspend fun deleteRecursively(context: Context, treeUri: Uri, rel: String): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val clean = rel.trim('/')
                if (clean.split('/').none { it.isNotEmpty() && it != "." }) return@withContext false
                val docUri = resolveUri(context, treeUri, clean) ?: return@withContext false
                try {
                    DocumentsContract.deleteDocument(context.contentResolver, docUri)
                } catch (_: Exception) {
                    false
                }
            } catch (_: Exception) {
                false
            }
        }

    suspend fun createFile(context: Context, treeUri: Uri, relParent: String, name: String): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val trimmed = name
                if (!isSafeDocumentName(trimmed)) return@withContext false
                if (!makeDirs(context, treeUri, relParent)) return@withContext false
                val parentUri = resolveUri(context, treeUri, relParent) ?: return@withContext false
                val parentMime = getMime(context, parentUri)
                if (parentMime != null && parentMime != DocumentsContract.Document.MIME_TYPE_DIR) {
                    return@withContext false
                }
                val parentDocId = try {
                    DocumentsContract.getDocumentId(parentUri)
                } catch (_: Exception) {
                    return@withContext false
                }
                val existing = lookupChild(context, treeUri, parentDocId, trimmed, ignoreCase = true)
                if (existing != null) return@withContext false
                val created = try {
                    DocumentsContract.createDocument(
                        context.contentResolver,
                        parentUri,
                        mimeOf(trimmed),
                        trimmed
                    )
                } catch (_: Exception) {
                    null
                }
                created != null
            } catch (_: Exception) {
                false
            }
        }

    suspend fun rename(context: Context, treeUri: Uri, rel: String, newName: String): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val trimmed = newName
                if (!isSafeDocumentName(trimmed)) return@withContext false
                if (rel.trim('/').split('/').none { it.isNotEmpty() && it != "." }) return@withContext false
                val docUri = resolveUri(context, treeUri, rel) ?: return@withContext false
                val slash = rel.lastIndexOf('/')
                val parentRel = if (slash < 0) "" else rel.substring(0, slash)
                val parentUri = resolveUri(context, treeUri, parentRel) ?: return@withContext false
                val parentDocId = try {
                    DocumentsContract.getDocumentId(parentUri)
                } catch (_: Exception) {
                    return@withContext false
                }
                val currentDocId = try {
                    DocumentsContract.getDocumentId(docUri)
                } catch (_: Exception) {
                    return@withContext false
                }
                val taken = lookupChild(context, treeUri, parentDocId, trimmed, ignoreCase = true)
                if (taken != null && taken.docId != currentDocId) return@withContext false
                DocumentsContract.renameDocument(context.contentResolver, docUri, trimmed) != null
            } catch (_: Exception) {
                false
            }
        }

    suspend fun copyIn(
        context: Context,
        treeUri: Uri,
        relParent: String,
        src: File,
        destName: String = src.name
    ): Boolean =
        withContext(Dispatchers.IO) {
            try {
                if (!src.exists() || !isSafeDocumentName(destName)) return@withContext false
                if (!makeDirs(context, treeUri, relParent)) return@withContext false
                val parentUri = resolveUri(context, treeUri, relParent) ?: return@withContext false
                val parentMime = getMime(context, parentUri)
                if (parentMime != null && parentMime != DocumentsContract.Document.MIME_TYPE_DIR) {
                    return@withContext false
                }
                val parentDocId = try {
                    DocumentsContract.getDocumentId(parentUri)
                } catch (_: Exception) {
                    return@withContext false
                }
                copyInRecursive(context, treeUri, parentUri, parentDocId, src, destName)
            } catch (_: Exception) {
                false
            }
        }

    suspend fun copyOut(context: Context, treeUri: Uri, rel: String, dst: File): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val clean = rel.trim('/')
                if (clean.split('/').none { it.isNotEmpty() && it != "." }) return@withContext false
                val docUri = resolveUri(context, treeUri, clean) ?: return@withContext false
                val parent = dst.absoluteFile.parentFile ?: return@withContext false
                if (!parent.isDirectory && !parent.mkdirs()) return@withContext false
                val staging = Files.createTempDirectory(parent.toPath(), ".karchiver-saf-").toFile()
                try {
                    val payload = File(staging, "payload")
                    if (!copyOutRecursive(context, treeUri, docUri, payload, HashSet())) return@withContext false
                    val target = dst.toPath()
                    val backup = File(staging, "backup")
                    val hadDestination = Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                    if (hadDestination) Files.move(target, backup.toPath())
                    try {
                        Files.move(payload.toPath(), target)
                    } catch (e: Exception) {
                        if (hadDestination) {
                            try {
                                Files.move(backup.toPath(), target)
                            } catch (_: Exception) {
                                KLog.w(TAG, "Copy rollback incomplete; backup retained at ${backup.absolutePath}")
                            }
                        }
                        return@withContext false
                    }
                    if (hadDestination) deleteSingle(backup)
                    true
                } finally {
                    // Never remove an original document retained after failed rollback.
                    if (!Files.exists(File(staging, "backup").toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        deleteSingle(staging)
                    }
                }
            } catch (_: Exception) {
                false
            }
        }

    private fun resolveUri(context: Context, treeUri: Uri, rel: String): Uri? {
        return try {
            val treeDocId = try {
                DocumentsContract.getTreeDocumentId(treeUri)
            } catch (_: Exception) {
                return null
            }
            var parentDocId = treeDocId
            val clean = rel.trim('/')
            if (clean.isEmpty()) {
                return DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
            }
            for (segment in clean.split('/')) {
                if (segment.isEmpty() || segment == ".") continue
                if (!isSafeDocumentName(segment)) return null
                val hit = lookupChild(context, treeUri, parentDocId, segment) ?: return null
                parentDocId = hit.docId
            }
            DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        } catch (_: Exception) {
            null
        }
    }

    private fun lookupChild(
        context: Context,
        treeUri: Uri,
        parentDocId: String,
        name: String,
        ignoreCase: Boolean = false
    ): ChildHit? {
        val direct = directLookupChild(context, treeUri, parentDocId, name)
        if (direct != null) {
            if (direct.hit != null || !ignoreCase) return direct.hit
        }
        return try {
            val childrenUri =
                DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
                val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                if (idIdx < 0 || nameIdx < 0) return null
                var caseInsensitiveHit: ChildHit? = null
                while (c.moveToNext()) {
                    val display = try {
                        c.getString(nameIdx)
                    } catch (_: Exception) {
                        null
                    } ?: continue
                    val exact = display == name
                    if (!exact && (!ignoreCase || caseInsensitiveHit != null || !display.equals(name, ignoreCase = true))) {
                        continue
                    }
                    val id = try {
                        c.getString(idIdx)
                    } catch (_: Exception) {
                        null
                    } ?: continue
                    val mime = if (mimeIdx < 0) {
                        null
                    } else {
                        try {
                            c.getString(mimeIdx)
                        } catch (_: Exception) {
                            null
                        }
                    }
                    val hit = ChildHit(id, mime, display)
                    if (exact) return hit
                    caseInsensitiveHit = hit
                }
                caseInsensitiveHit
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun getMime(context: Context, docUri: Uri): String? {
        return try {
            context.contentResolver.query(
                docUri,
                arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE),
                null,
                null,
                null
            )?.use { c ->
                if (!c.moveToFirst()) return null
                val idx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                if (idx < 0) return null
                try {
                    c.getString(idx)
                } catch (_: Exception) {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun getModified(context: Context, docUri: Uri): Long {
        return try {
            context.contentResolver.query(
                docUri,
                arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED),
                null,
                null,
                null
            )?.use { c ->
                if (!c.moveToFirst()) return 0L
                val idx = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                if (idx < 0) return 0L
                try {
                    c.getLong(idx)
                } catch (_: Exception) {
                    0L
                }
            } ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    private fun copyInRecursive(
        context: Context,
        treeUri: Uri,
        parentUri: Uri,
        parentDocId: String,
        src: File,
        destName: String = src.name
    ): Boolean {
        return try {
            if (!isSafeDocumentName(destName)) return false
            val isSymlink = try {
                Files.isSymbolicLink(src.toPath())
            } catch (_: Exception) {
                false
            }
            if (isSymlink) {
                KLog.w(TAG, "copyInRecursive skipped symlink: ${src.name}")
                return true
            }
            val resolver = context.contentResolver
            if (src.isDirectory) {
                val kids = src.listFiles() ?: return false
                val existing = lookupChild(context, treeUri, parentDocId, destName, ignoreCase = true)
                val restoreName = existing?.displayName ?: destName
                if (existing != null) {
                    val existingUri =
                        DocumentsContract.buildDocumentUriUsingTree(treeUri, existing.docId)
                    val existingMime = existing.mime ?: getMime(context, existingUri)
                    if (existingMime != DocumentsContract.Document.MIME_TYPE_DIR) {
                        // A type conflict must not destroy the existing document.
                        return false
                    }
                }
                val token = UUID.randomUUID().toString()
                val tempName = ".karchiver-$token-dir"
                val bakName = ".karchiver-$token-bak"
                val tempUri = try {
                    DocumentsContract.createDocument(
                        resolver,
                        parentUri,
                        DocumentsContract.Document.MIME_TYPE_DIR,
                        tempName
                    )
                } catch (_: Exception) {
                    null
                } ?: return false
                val tempDocId = try {
                    DocumentsContract.getDocumentId(tempUri)
                } catch (_: Exception) {
                    runCatching { DocumentsContract.deleteDocument(resolver, tempUri) }
                    return false
                }
                val tempDirUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, tempDocId)
                var stagedUri: Uri? = tempDirUri
                var backupUri: Uri? = null
                var published = false
                try {
                    for (kid in kids) {
                        if (!copyInRecursive(context, treeUri, tempDirUri, tempDocId, kid)) return false
                    }
                    if (existing != null) {
                        val existingUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, existing.docId)
                        backupUri = DocumentsContract.renameDocument(resolver, existingUri, bakName)
                            ?: return false
                    }
                    val finalUri = DocumentsContract.renameDocument(resolver, tempDirUri, destName)
                        ?: return false
                    stagedUri = finalUri
                    if (getDisplayName(context, finalUri) != destName) return false
                    published = true
                    true
                } finally {
                    if (published) {
                        backupUri?.let { runCatching { DocumentsContract.deleteDocument(resolver, it) } }
                    } else {
                        stagedUri?.let { runCatching { DocumentsContract.deleteDocument(resolver, it) } }
                        backupUri?.let {
                            val restored = runCatching { DocumentsContract.renameDocument(resolver, it, restoreName) }.getOrNull()
                            if (restored == null || getDisplayName(context, restored) != restoreName) {
                                KLog.w(TAG, "Directory copy rollback incomplete; backup retained: $bakName")
                            }
                        }
                    }
                }
            } else {
                if (!Files.isRegularFile(src.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
                val existing = lookupChild(context, treeUri, parentDocId, destName, ignoreCase = true)
                val restoreName = existing?.displayName ?: destName
                if (existing != null) {
                    val existingUri =
                        DocumentsContract.buildDocumentUriUsingTree(treeUri, existing.docId)
                    val existingMime = existing.mime ?: getMime(context, existingUri)
                    if (existingMime == DocumentsContract.Document.MIME_TYPE_DIR) return false
                }
                val token = UUID.randomUUID().toString()
                val tempName = ".karchiver-$token-part"
                val bakName = ".karchiver-$token-bak"
                val tempUri = DocumentsContract.createDocument(
                    resolver, parentUri, "application/octet-stream", tempName
                ) ?: return false
                var stagedUri: Uri? = tempUri
                var backupUri: Uri? = null
                var published = false
                try {
                    resolver.openOutputStream(tempUri, "w")?.use { stream ->
                        src.inputStream().use { ins -> ins.copyTo(stream) }
                    } ?: return false
                    if (existing != null) {
                        val existingUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, existing.docId)
                        // Never delete the original when the provider cannot rename it.
                        backupUri = DocumentsContract.renameDocument(resolver, existingUri, bakName)
                            ?: return false
                    }
                    val finalUri = DocumentsContract.renameDocument(resolver, tempUri, destName)
                        ?: return false
                    stagedUri = finalUri
                    if (getDisplayName(context, finalUri) != destName) return false
                    published = true
                    true
                } finally {
                    if (published) {
                        backupUri?.let { runCatching { DocumentsContract.deleteDocument(resolver, it) } }
                    } else {
                        stagedUri?.let { runCatching { DocumentsContract.deleteDocument(resolver, it) } }
                        backupUri?.let {
                            val restored = runCatching { DocumentsContract.renameDocument(resolver, it, restoreName) }.getOrNull()
                            if (restored == null || getDisplayName(context, restored) != restoreName) {
                                KLog.w(TAG, "Copy rollback incomplete; backup retained: $bakName")
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            KLog.w(TAG, "copyInRecursive failed for $destName: ${e.message}")
            false
        }
    }

    private fun getDisplayName(context: Context, docUri: Uri): String? =
        runCatching {
            context.contentResolver.query(
                docUri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null
            )?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()

    private fun copyOutRecursive(
        context: Context,
        treeUri: Uri,
        docUri: Uri,
        dst: File,
        ancestors: MutableSet<String>
    ): Boolean {
        val docId = runCatching { DocumentsContract.getDocumentId(docUri) }.getOrNull() ?: return false
        if (!ancestors.add(docId)) return false
        try {
            val resolver = context.contentResolver
            val mime = getMime(context, docUri) ?: return false
            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                if (!dst.mkdir()) return false
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
                val names = HashSet<String>()
                return resolver.query(childrenUri, projection, null, null, null)?.use { c ->
                    val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    if (idIdx < 0 || nameIdx < 0) return false
                    while (c.moveToNext()) {
                        val name = c.getString(nameIdx) ?: return false
                        val childId = c.getString(idIdx) ?: return false
                        val child = safeDocumentChild(dst, name) ?: return false
                        if (!names.add(name)) return false
                        val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                        if (!copyOutRecursive(context, treeUri, childUri, child, ancestors)) return false
                    }
                    true
                } ?: false
            }
            resolver.openInputStream(docUri)?.use { input ->
                dst.outputStream().use { output -> input.copyTo(output) }
            } ?: return false
            val modified = getModified(context, docUri)
            if (modified > 0L) dst.setLastModified(modified)
            return true
        } catch (_: Exception) {
            return false
        } finally {
            ancestors.remove(docId)
        }
    }

    internal fun isSafeDocumentName(name: String): Boolean =
        name.isNotEmpty() && name != "." && name != ".." &&
            name.none { it == '/' || it == '\\' || it == '\u0000' }

    internal fun safeDocumentChild(parent: File, name: String): File? {
        if (!isSafeDocumentName(name)) return null
        val child = File(parent, name)
        return child.takeIf { it.parentFile == parent }
    }

    internal fun matchesRenamedDocId(finalId: String, destName: String): Boolean =
        finalId.endsWith("/$destName") || finalId.endsWith(":$destName") || finalId == destName

    private fun mimeOf(name: String): String {
        return try {
            val ext = name.substringAfterLast('.', "").lowercase()
            if (ext.isEmpty()) return "application/octet-stream"
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        } catch (_: Exception) {
            "application/octet-stream"
        }
    }
}
