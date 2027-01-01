package com.kerneldroid.karchiver.data.storage

import com.kerneldroid.karchiver.data.bestEffort
import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import com.kerneldroid.karchiver.data.TransferLengthException
import com.kerneldroid.karchiver.data.checkSourceUnchanged
import com.kerneldroid.karchiver.data.checkTransferActive
import com.kerneldroid.karchiver.data.deleteSingle
import com.kerneldroid.karchiver.data.log.KLog
import com.kerneldroid.karchiver.data.rethrowIfTransferAborted
import com.kerneldroid.karchiver.data.transferCancellation
import com.kerneldroid.karchiver.data.transferStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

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

    // A provider may legitimately return an incomplete cursor and ask the
    // caller to retry. Treat it as unavailable, not as permission to overwrite.
    private fun android.database.Cursor.requireCompleteListing() {
        val state = extras
        if (state.getBoolean(DocumentsContract.EXTRA_LOADING) ||
            state.getString(DocumentsContract.EXTRA_ERROR) != null
        ) throw IOException("Document listing unavailable")
    }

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
        listEntries(context, treeUri, rel, requireFileSizes = false)

    internal suspend fun listEntries(
        context: Context, treeUri: Uri, rel: String, requireFileSizes: Boolean,
        maxEntries: Int = Int.MAX_VALUE
    ): List<SafEntry>? =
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
                    c.requireCompleteListing()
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
                    val seen = HashSet<String>()
                    while (c.moveToNext()) {
                        if (out.size >= maxEntries) return@withContext null
                        try {
                            val name = c.getString(nameIdx) ?: return@withContext null
                            if (!isSafeDocumentName(name) || !seen.add(name)) return@withContext null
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
                            if (requireFileSizes && (mime == null || (!isDir && (sizeIdx < 0 || c.isNull(sizeIdx))))) {
                                return@withContext null
                            }
                            val size = if (isDir || sizeIdx < 0) {
                                0L
                            } else {
                                try {
                                    c.getLong(sizeIdx)
                                } catch (_: Exception) {
                                    if (requireFileSizes) return@withContext null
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
                            return@withContext null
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
        destName: String = src.name,
        replaceExisting: Boolean = true,
        isCancelled: () -> Boolean = { false }
    ): Boolean = copyIn(context, treeUri, relParent, src, destName, replaceExisting, isCancelled, false)

    /** Extraction can merge folders. Ordinary copy retains its existing replacement policy. */
    internal suspend fun copyIn(
        context: Context,
        treeUri: Uri,
        relParent: String,
        src: File,
        destName: String = src.name,
        replaceExisting: Boolean = true,
        isCancelled: () -> Boolean = { false },
        mergeDirectories: Boolean
    ): Boolean =
        withContext(Dispatchers.IO) {
            val stop = transferCancellation(isCancelled)
            try {
                checkTransferActive(stop)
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
                copyInRecursive(
                    context, treeUri, parentUri, parentDocId, src, destName,
                    replaceExisting, stop, mergeDirectories
                )
            } catch (e: Exception) {
                e.rethrowIfTransferAborted()
                false
            }
        }

    suspend fun copyOut(
        context: Context,
        treeUri: Uri,
        rel: String,
        dst: File,
        isCancelled: () -> Boolean = { false }
    ): Boolean =
        withContext(Dispatchers.IO) {
            val stop = transferCancellation(isCancelled)
            try {
                checkTransferActive(stop)
                val clean = rel.trim('/')
                if (clean.split('/').none { it.isNotEmpty() && it != "." }) return@withContext false
                val docUri = resolveUri(context, treeUri, clean) ?: return@withContext false
                val parent = dst.absoluteFile.parentFile ?: return@withContext false
                if (!parent.isDirectory && !parent.mkdirs()) return@withContext false
                val staging = Files.createTempDirectory(parent.toPath(), ".karchiver-saf-").toFile()
                try {
                    val payload = File(staging, "payload")
                    if (!copyOutRecursive(context, treeUri, docUri, payload, HashSet(), stop)) return@withContext false
                    checkTransferActive(stop)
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
            } catch (e: Exception) {
                e.rethrowIfTransferAborted()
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
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val listing = context.contentResolver.query(childrenUri, projection, null, null, null)
            ?: throw IOException("Document listing unavailable")
        return listing.use { c ->
            c.requireCompleteListing()
            val idIdx = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            var hit: ChildHit? = null
            var ambiguous = false
            while (c.moveToNext()) {
                val display = c.getString(nameIdx) ?: throw IOException("Missing document name")
                val exact = display == name
                if (!exact && (!ignoreCase || !display.equals(name, ignoreCase = true))) continue
                val id = c.getString(idIdx) ?: throw IOException("Missing document ID")
                val previous = hit
                when {
                    previous == null || (exact && previous.displayName != name) -> {
                        hit = ChildHit(id, if (mimeIdx < 0) null else c.getString(mimeIdx), display)
                        ambiguous = false
                    }
                    previous.docId != id && (exact || previous.displayName != name) -> ambiguous = true
                }
            }
            if (ambiguous) throw IOException("Ambiguous document name")
            hit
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

    private data class DocumentInfo(val mime: String?, val size: Long?, val modified: Long?)

    private fun documentInfo(context: Context, uri: Uri): DocumentInfo? {
        return context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return null
            fun number(column: String): Long? {
                val i = cursor.getColumnIndex(column)
                return if (i < 0 || cursor.isNull(i)) null else cursor.getLong(i).takeIf { it >= 0L }
            }
            val mimeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            DocumentInfo(
                if (mimeIndex < 0) null else cursor.getString(mimeIndex),
                number(DocumentsContract.Document.COLUMN_SIZE),
                number(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            )
        }
    }

    private fun copyInRecursive(
        context: Context,
        treeUri: Uri,
        parentUri: Uri,
        parentDocId: String,
        src: File,
        destName: String,
        replaceExisting: Boolean,
        isCancelled: () -> Boolean,
        mergeDirectories: Boolean = false
    ): Boolean {
        return try {
            checkTransferActive(isCancelled)
            if (!isSafeDocumentName(destName)) return false
            val isSymlink = try {
                Files.isSymbolicLink(src.toPath())
            } catch (_: Exception) {
                false
            }
            if (isSymlink) {
                KLog.w(TAG, "Cannot copy a symbolic link to the document provider")
                return false
            }
            val resolver = context.contentResolver
            val before = Files.readAttributes(src.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            val existing = lookupChild(context, treeUri, parentDocId, destName, ignoreCase = true)
            if (existing != null && !replaceExisting && !(mergeDirectories && before.isDirectory)) {
                throw FileAlreadyExistsException(destName)
            }
            val restoreName = existing?.displayName ?: destName
            if (before.isDirectory) {
                val kids = src.listFiles() ?: return false
                if (existing != null) {
                    val existingUri =
                        DocumentsContract.buildDocumentUriUsingTree(treeUri, existing.docId)
                    val existingMime = existing.mime ?: getMime(context, existingUri)
                    if (existingMime != DocumentsContract.Document.MIME_TYPE_DIR) {
                        // A type conflict must not destroy the existing document.
                        return false
                    }
                    if (mergeDirectories) {
                        // Extraction merges an existing tree. Replacing the entire
                        // folder with a selected subset would erase unrelated files.
                        for (kid in kids) {
                            checkTransferActive(isCancelled)
                            if (!copyInRecursive(
                                    context, treeUri, existingUri, existing.docId, kid, kid.name,
                                    replaceExisting, isCancelled, mergeDirectories = true
                                )
                            ) return false
                        }
                        checkTransferActive(isCancelled)
                        checkSourceUnchanged(src.toPath(), before)
                        return true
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
                    bestEffort { DocumentsContract.deleteDocument(resolver, tempUri) }
                    return false
                }
                val tempDirUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, tempDocId)
                var stagedUri: Uri? = tempDirUri
                var backupUri: Uri? = null
                var published = false
                try {
                    for (kid in kids) {
                        if (!copyInRecursive(context, treeUri, tempDirUri, tempDocId, kid, kid.name, false, isCancelled)) {
                            return false
                        }
                    }
                    checkTransferActive(isCancelled)
                    checkSourceUnchanged(src.toPath(), before)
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
                        backupUri?.let { bestEffort { DocumentsContract.deleteDocument(resolver, it) } }
                    } else {
                        stagedUri?.let { bestEffort { DocumentsContract.deleteDocument(resolver, it) } }
                        backupUri?.let {
                            val restored = runCatching { DocumentsContract.renameDocument(resolver, it, restoreName) }.getOrNull()
                            if (restored == null || getDisplayName(context, restored) != restoreName) {
                                KLog.w(TAG, "Directory copy rollback incomplete; backup retained: $bakName")
                            }
                        }
                    }
                }
            } else {
                if (!before.isRegularFile) return false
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
                    val written = resolver.openOutputStream(tempUri, "w")?.use { stream ->
                        src.inputStream().use { ins -> transferStream(ins, stream, isCancelled, before.size()) }
                    } ?: return false
                    checkTransferActive(isCancelled)
                    checkSourceUnchanged(src.toPath(), before)
                    val reported = documentInfo(context, tempUri)?.size
                    if (reported != null && reported != written) throw TransferLengthException(written, reported)
                    checkTransferActive(isCancelled)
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
                        backupUri?.let { bestEffort { DocumentsContract.deleteDocument(resolver, it) } }
                    } else {
                        stagedUri?.let { bestEffort { DocumentsContract.deleteDocument(resolver, it) } }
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
            e.rethrowIfTransferAborted()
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
        ancestors: MutableSet<String>,
        isCancelled: () -> Boolean
    ): Boolean {
        checkTransferActive(isCancelled)
        val docId = runCatching { DocumentsContract.getDocumentId(docUri) }.getOrNull() ?: return false
        if (!ancestors.add(docId)) return false
        try {
            val resolver = context.contentResolver
            val info = documentInfo(context, docUri) ?: return false
            if (info.mime == null) return false
            if (info.mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                if (!dst.mkdir()) return false
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
                val names = HashSet<String>()
                return resolver.query(childrenUri, projection, null, null, null)?.use { c ->
                    // A loading cursor can contain only part of a cloud folder.
                    // Never mark it complete or proceed to source deletion.
                    val extras = c.extras
                    if (extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                        extras.getString(DocumentsContract.EXTRA_ERROR) != null
                    ) return false
                    val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    if (idIdx < 0 || nameIdx < 0) return false
                    while (c.moveToNext()) {
                        val name = c.getString(nameIdx) ?: return false
                        val childId = c.getString(idIdx) ?: return false
                        val child = safeDocumentChild(dst, name) ?: return false
                        if (!names.add(name)) return false
                        val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                        if (!copyOutRecursive(context, treeUri, childUri, child, ancestors, isCancelled)) return false
                    }
                    true
                } ?: false
            }
            resolver.openInputStream(docUri)?.use { input ->
                Files.newOutputStream(dst.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { output ->
                    transferStream(input, output, isCancelled, info.size)
                }
            } ?: return false
            info.modified?.takeIf { it > 0L }?.let { dst.setLastModified(it) }
            return true
        } catch (e: Exception) {
            e.rethrowIfTransferAborted()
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
