package com.kerneldroid.karchiver.data

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import com.kerneldroid.karchiver.data.elevation.NightzukuEngine
import com.kerneldroid.karchiver.data.elevation.RootEngine
import com.kerneldroid.karchiver.data.elevation.ShizukuEngine
import com.kerneldroid.karchiver.data.elevation.canUseElevatedForPath
import com.kerneldroid.karchiver.data.elevation.elevationEngineFor
import com.kerneldroid.karchiver.data.elevation.isAndroidDataOrObbPath
import com.kerneldroid.karchiver.data.elevation.isAndroidSystemPath
import com.kerneldroid.karchiver.data.storage.SafBridge
import com.kerneldroid.karchiver.data.storage.SafGrants
import com.kerneldroid.karchiver.data.storage.loadAppVolumes
import com.kerneldroid.karchiver.text.api.DirectoryEntry
import com.kerneldroid.karchiver.text.api.LineEnding
import com.kerneldroid.karchiver.text.api.LoadedTextDocument
import com.kerneldroid.karchiver.text.api.TextAccessMode
import com.kerneldroid.karchiver.text.api.TextDocumentBackend
import com.kerneldroid.karchiver.text.api.TextDocumentSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

object KArchiverTaskIdAllocator {
    private val seq = AtomicLong(1_000_000L)
    fun next(): Long = seq.incrementAndGet()
}

class KArchiverTextBackend internal constructor(
    private val appContext: Context,
    /** Instrumentation fixtures only: extra providers treated like a supported verified-path provider. */
    private val isFixturePathProvider: (ProviderInfo) -> Boolean,
    private val hooks: ExternalEditHooks
) : TextDocumentBackend {

    constructor(appContext: Context) : this(appContext, { false }, ExternalEditHooks.NONE)

    private val settingsRepo = SettingsRepository(appContext)
    private val safGrants = SafGrants(appContext)
    private val safBridge = SafBridge(appContext, safGrants)
    private val lastSaveNotice = java.util.concurrent.atomic.AtomicReference<String?>(null)
    private val externalEditSessions = SessionBindings<TextDocumentSource.UriDocument, ExternalEditBinding>()
    private val externalEditSaveLock = Mutex()

    override fun consumeLastSaveNotice(): String? = lastSaveNotice.getAndSet(null)

    override suspend fun loadDocument(
        source: TextDocumentSource,
        passwordChars: CharArray?
    ): Result<LoadedTextDocument> = withContext(Dispatchers.IO) {
        runCatching {
            when (source) {
                is TextDocumentSource.ArchiveEntry -> loadArchiveEntry(source, passwordChars)
                is TextDocumentSource.LocalFile -> loadLocalFile(source)
                is TextDocumentSource.UriDocument -> loadUriDocument(source)
                is TextDocumentSource.Scratch -> LoadedTextDocument(
                    source = source,
                    bytes = ByteArray(0),
                    accessMode = TextAccessMode.LOCAL_WRITABLE
                )
            }
        }
    }

    override suspend fun saveDocument(
        source: TextDocumentSource,
        bytes: ByteArray,
        passwordChars: CharArray?
    ): Result<TextAccessMode> = withContext(Dispatchers.IO) {
        lastSaveNotice.set(null)
        runCatching {
            when (source) {
                is TextDocumentSource.ArchiveEntry -> {
                    val archive = File(source.archivePath)
                    val canonArchive = canonicalOrNull(archive) ?: error("Invalid archive path")
                    if (isOwnPrivatePath(canonArchive.absolutePath) || isInsideCacheDir(canonArchive)) {
                        error("Archive is read-only")
                    }
                    if (!source.editable ||
                        !FormatRegistry.isEditableArchiveName(canonArchive.name) ||
                        !canonArchive.isFile ||
                        !canonArchive.canWrite() ||
                        isAndroidSystemPath(canonArchive.absolutePath)
                    ) {
                        error("Archive is read-only")
                    }
                    if (!RustBridge.isLoaded()) error("Native engine unavailable")
                    val taskId = KArchiverTaskIdAllocator.next()
                    withWipedPasswordSource(null, passwordChars) { pwBytes ->
                        RustBridge.updateArchiveEntryBytes(
                            taskId = taskId,
                            archivePath = canonArchive.absolutePath,
                            entryName = source.entryPath,
                            content = bytes,
                            password = pwBytes
                        )
                    }
                    lastSaveNotice.set(
                        formatArchiveEditSecurityNotice(
                            appContext,
                            RustBridge.consumeArchiveEditNotice(taskId)
                        )
                    )
                    TextAccessMode.ARCHIVE_EDITABLE
                }
                is TextDocumentSource.LocalFile -> {
                    val rawFile = File(source.path)
                    val canonFile = canonicalOrNull(rawFile) ?: error("Invalid file path")
                    if (isOwnPrivatePath(canonFile.absolutePath) || isInsideCacheDir(canonFile)) {
                        error("Application private/cache files are read-only")
                    }
                    if (isAndroidSystemPath(canonFile.absolutePath)) {
                        error("Root/system directories are read-only in KArchiver Text")
                    }
                    if (canonFile.canWrite() || (!canonFile.exists() && canonFile.parentFile?.canWrite() == true)) {
                        writeAtomicLocal(canonFile, bytes)
                        TextAccessMode.LOCAL_WRITABLE
                    } else {
                        val settings = settingsRepo.settings.first()
                        val shizuku = shizukuOnlyEngine(settings.elevationMode)
                        if (shizuku != null &&
                            isAndroidDataOrObbPath(canonFile.absolutePath) &&
                            canUseElevatedForPath(canonFile.absolutePath, write = true, settings.elevatedScopes)
                        ) {
                            writeAtomicShizuku(shizuku, canonFile, bytes)
                            TextAccessMode.SHIZUKU_WRITABLE
                        } else {
                            error("File is not writable")
                        }
                    }
                }
                is TextDocumentSource.UriDocument -> {
                    val uri = Uri.parse(source.uriString)
                    if (uri.authority.equals("${appContext.packageName}.provider", ignoreCase = true)) {
                        error("Internal provider URIs cannot be overwritten")
                    }
                    if (!source.canWrite) {
                        externalEditSaveLock.withLock {
                            val binding = externalEditSessions.get(source) ?: error("Document is read-only")
                            val saved = try {
                                if (binding.needsReopen) {
                                    throw ExternalSaveException(ExternalSaveException.Outcome.REOPEN_REQUIRED)
                                }
                                if (bytes.size.toLong() > MAX_TEXT_BYTES) {
                                    throw ExternalSaveException(ExternalSaveException.Outcome.TOO_LARGE)
                                }
                                when (binding.route) {
                                    ExternalEditRoute.LOCAL_FILE -> saveVerifiedLocalDocument(uri, binding, bytes)
                                    ExternalEditRoute.MEDIA_STORE -> saveVerifiedMediaStoreDocument(uri, binding, bytes)
                                }
                            } catch (e: ExternalSaveException) {
                                if (e.invalidatesSession) externalEditSessions.put(source, binding.copy(needsReopen = true))
                                throw IOException(externalSaveMessage(e.outcome), e)
                            }
                            externalEditSessions.put(source, saved)
                        }
                        return@runCatching TextAccessMode.LOCAL_WRITABLE
                    }
                    val out = runCatching { appContext.contentResolver.openOutputStream(uri, "wt") }.getOrNull()
                        ?: runCatching { appContext.contentResolver.openOutputStream(uri, "rwt") }.getOrNull()
                        ?: error("Cannot open URI for truncated writing")
                    out.use {
                        it.write(bytes)
                        it.flush()
                    }
                    TextAccessMode.LOCAL_WRITABLE
                }
                is TextDocumentSource.Scratch -> error("Use Save As for untitled documents")
            }
        }
    }

    override suspend fun saveAsLocal(
        suggestedName: String,
        bytes: ByteArray,
        targetDir: String,
        overwrite: Boolean
    ): Result<TextDocumentSource.LocalFile> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanName = sanitizeFileName(suggestedName)
            val rawDir = File(targetDir)
            val canonDir = canonicalOrNull(rawDir) ?: error("Invalid target directory")
            if (isOwnPrivatePath(canonDir.absolutePath) || isInsideCacheDir(canonDir)) {
                error("Cannot save into application private/cache directories")
            }
            if (isAndroidSystemPath(canonDir.absolutePath)) {
                error("Cannot save into root/system directories")
            }
            val rawTarget = File(canonDir, cleanName)
            val canonTarget = canonicalOrNull(rawTarget) ?: error("Invalid target file path")
            if (canonTarget.parentFile != canonDir) {
                error("Path traversal is not allowed")
            }
            if (isOwnPrivatePath(canonTarget.absolutePath) || isAndroidSystemPath(canonTarget.absolutePath)) {
                error("Cannot save into protected directories")
            }
            val settings = settingsRepo.settings.first()
            val shizuku = shizukuOnlyEngine(settings.elevationMode)
            val mode = if (canonDir.canWrite()) {
                if (!overwrite && canonTarget.exists()) {
                    error("Target file already exists")
                }
                writeAtomicLocal(canonTarget, bytes)
                TextAccessMode.LOCAL_WRITABLE
            } else if (shizuku != null &&
                isAndroidDataOrObbPath(canonTarget.absolutePath) &&
                canUseElevatedForPath(canonTarget.absolutePath, write = true, settings.elevatedScopes)
            ) {
                if (!overwrite && shizuku.stat(canonTarget.absolutePath) != null) {
                    error("Target file already exists")
                }
                writeAtomicShizuku(shizuku, canonTarget, bytes)
                TextAccessMode.SHIZUKU_WRITABLE
            } else {
                error("Target directory is not writable")
            }
            TextDocumentSource.LocalFile(canonTarget.absolutePath, mode)
        }
    }

    override suspend fun checkLocalFileExists(dirPath: String, fileName: String): Boolean =
        withContext(Dispatchers.IO) {
            val cleanName = runCatching { sanitizeFileName(fileName) }.getOrNull() ?: return@withContext false
            val canonDir = canonicalOrNull(File(dirPath)) ?: return@withContext false
            val canonTarget = canonicalOrNull(File(canonDir, cleanName)) ?: return@withContext false
            if (canonTarget.parentFile != canonDir) return@withContext false
            if (canonTarget.exists()) return@withContext true
            val settings = settingsRepo.settings.first()
            val shizuku = shizukuOnlyEngine(settings.elevationMode)
            if (shizuku != null &&
                isAndroidDataOrObbPath(canonTarget.absolutePath) &&
                canUseElevatedForPath(canonTarget.absolutePath, write = false, settings.elevatedScopes)
            ) {
                shizuku.stat(canonTarget.absolutePath) != null
            } else {
                false
            }
        }

    override suspend fun getSourceModifiedMillis(source: TextDocumentSource): Long =
        withContext(Dispatchers.IO) {
            val targetPath = when (source) {
                is TextDocumentSource.LocalFile -> source.path
                is TextDocumentSource.ArchiveEntry -> source.archivePath
                else -> return@withContext 0L
            }
            modifiedMillisForPath(targetPath)
        }

    private suspend fun modifiedMillisForPath(path: String): Long {
        val direct = File(path).lastModified()
        if (direct > 0L) return direct
        val settings = settingsRepo.settings.first()
        val eng = elevationEngineFor(settings.elevationMode)
        return if (eng != null &&
            canUseElevatedForPath(path, write = false, settings.elevatedScopes)
        ) {
            eng.stat(path)?.modified ?: 0L
        } else {
            0L
        }
    }

    override suspend fun listDirectory(dirPath: String?): Result<Pair<String, List<DirectoryEntry>>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val resolved = dirPath?.takeIf { it.isNotBlank() }
                    ?: Environment.getExternalStorageDirectory().absolutePath
                val dir = canonicalOrNull(File(resolved)) ?: error("Invalid directory")
                if (isOwnPrivatePath(dir.absolutePath) || isAndroidSystemPath(dir.absolutePath)) {
                    error("Directory is restricted")
                }
                val settings = settingsRepo.settings.first()
                val rawFiles = dir.listFiles()?.toList()
                val entries = if (rawFiles != null) {
                    rawFiles.map { f ->
                        val p = f.absolutePath
                        DirectoryEntry(
                            name = f.name,
                            path = p,
                            isDirectory = f.isDirectory,
                            size = if (f.isDirectory) 0L else f.length(),
                            isShizukuPath = isAndroidDataOrObbPath(p),
                            isRootReadOnly = isAndroidSystemPath(p)
                        )
                    }
                } else {
                    // Save As does not allow root writes; only Shizuku/Nightzuku directories are listed here.
                    val eng = shizukuOnlyEngine(settings.elevationMode)
                    if (eng != null && canUseElevatedForPath(dir.absolutePath, write = false, settings.elevatedScopes)) {
                        eng.listDetailed(dir)?.map { e ->
                            val p = e.file.absolutePath
                            DirectoryEntry(
                                name = e.file.name,
                                path = p,
                                isDirectory = e.isDirectory,
                                size = e.size,
                                isShizukuPath = isAndroidDataOrObbPath(p),
                                isRootReadOnly = isAndroidSystemPath(p)
                            )
                        } ?: emptyList()
                    } else {
                        emptyList()
                    }
                }
                val sorted = entries.sortedWith(
                    compareByDescending<DirectoryEntry> { it.isDirectory }
                        .thenBy { it.name.lowercase() }
                )
                dir.absolutePath to sorted
            }
        }

    private suspend fun loadArchiveEntry(
        source: TextDocumentSource.ArchiveEntry,
        passwordChars: CharArray?
    ): LoadedTextDocument {
        if (!RustBridge.isLoaded()) error("Native engine unavailable")
        val archive = canonicalOrNull(File(source.archivePath)) ?: error("Invalid archive path")
        if (isOwnPrivatePath(archive.absolutePath) && !isAllowedStagedCacheFile(archive)) {
            error("Access to application private files is denied")
        }
        val taskId = KArchiverTaskIdAllocator.next()
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                runCatching { RustBridge.cancelTask(taskId) }
            }
        }
        val bytes = try {
            withWipedPasswordSource(null, passwordChars) { pwBytes ->
                if (archive.canRead()) {
                    RustBridge.readArchiveEntryBytes(
                        taskId = taskId,
                        archivePath = archive.absolutePath,
                        entryName = source.entryPath,
                        password = pwBytes,
                        maxBytes = MAX_TEXT_BYTES
                    )
                } else {
                    val volumes = runCatching { loadAppVolumes(appContext) }.getOrDefault(emptyList())
                    val pfd = safBridge.openReadFdFor(archive, volumes)
                        ?: shizukuOrElevatedReadFd(archive.absolutePath)
                    if (pfd != null) {
                        try {
                            RustBridge.readArchiveEntryBytesFd(
                                taskId = taskId,
                                fd = pfd.fd,
                                entryName = source.entryPath,
                                password = pwBytes,
                                maxBytes = MAX_TEXT_BYTES,
                                nameHint = archive.name
                            )
                        } finally {
                            runCatching { pfd.close() }
                        }
                    } else {
                        val settings = settingsRepo.settings.first()
                        val eng = elevationEngineFor(settings.elevationMode)
                            ?.takeIf { canUseElevatedForPath(archive.absolutePath, write = false, settings.elevatedScopes) }
                            ?: error("Cannot read archive")
                        val st = eng.stat(archive.absolutePath) ?: error("Cannot read archive")
                        if (st.isDirectory) error("Not a regular file")
                        if (st.size > MAX_ARCHIVE_STAGE_BYTES) {
                            error("Archive exceeds ${MAX_ARCHIVE_STAGE_BYTES / (1024L * 1024L)} MiB staging limit")
                        }
                        val stageDir = File(appContext.cacheDir, "elevated-text-stage-${UUID.randomUUID()}").apply { mkdirs() }
                        val staged = File(stageDir, archive.name.ifEmpty { "archive" })
                        try {
                            val copied = if (eng is RootEngine) {
                                eng.stageFileForAppRead(archive, staged, MAX_ARCHIVE_STAGE_BYTES)
                            } else {
                                eng.copyInto(archive, staged)
                            }
                            if (!copied || !staged.isFile || !staged.canRead()) {
                                error("Cannot read archive")
                            }
                            if (staged.length() > MAX_ARCHIVE_STAGE_BYTES) {
                                error("Archive exceeds ${MAX_ARCHIVE_STAGE_BYTES / (1024L * 1024L)} MiB staging limit")
                            }
                            RustBridge.readArchiveEntryBytes(
                                taskId = taskId,
                                archivePath = staged.absolutePath,
                                entryName = source.entryPath,
                                password = pwBytes,
                                maxBytes = MAX_TEXT_BYTES
                            )
                        } finally {
                            runCatching { deleteSingle(stageDir) }
                        }
                    }
                }
            }
        } finally {
            cancelHandle?.dispose()
        }
        val editable = source.editable &&
            FormatRegistry.isEditableArchiveName(archive.name) &&
            archive.isFile &&
            archive.canWrite() &&
            !isInsideCacheDir(archive) &&
            !isAndroidSystemPath(archive.absolutePath)
        val (charsetName, bomLen) = detectCharsetAndBom(bytes)
        return LoadedTextDocument(
            source = source.copy(editable = editable),
            bytes = bytes,
            accessMode = if (editable) TextAccessMode.ARCHIVE_EDITABLE else TextAccessMode.ARCHIVE_READ_ONLY,
            charsetName = charsetName,
            bomLength = bomLen,
            lineEnding = detectLineEnding(bytes, charsetName, bomLen),
            lastModifiedMillis = modifiedMillisForPath(archive.absolutePath)
        )
    }

    private suspend fun loadLocalFile(source: TextDocumentSource.LocalFile): LoadedTextDocument {
        val rawFile = File(source.path)
        val canonFile = canonicalOrNull(rawFile) ?: error("Invalid file path")
        val inCache = isInsideCacheDir(canonFile)
        if (isOwnPrivatePath(canonFile.absolutePath) && !isAllowedStagedCacheFile(canonFile)) {
            error("Access to application private files is denied")
        }
        val isRootPath = isAndroidSystemPath(canonFile.absolutePath)
        val settings = settingsRepo.settings.first()
        val bytes = if (canonFile.canRead()) {
            if (!canonFile.isFile) error("Not a regular file")
            canonFile.inputStream().use { ins -> readBounded(ins, MAX_TEXT_BYTES) }
        } else {
            val eng = elevationEngineFor(settings.elevationMode)
            if (eng != null && canUseElevatedForPath(canonFile.absolutePath, write = false, settings.elevatedScopes)) {
                val pfd = eng.openReadFd(canonFile.absolutePath)
                if (pfd != null) {
                    ParcelFileDescriptor.AutoCloseInputStream(pfd).use { ins ->
                        readBounded(ins, MAX_TEXT_BYTES)
                    }
                } else {
                    val st = eng.stat(canonFile.absolutePath) ?: error("Cannot open elevated file")
                    if (st.isDirectory) error("Not a regular file")
                    if (st.size > MAX_TEXT_BYTES) {
                        error("File exceeds ${MAX_TEXT_BYTES / (1024L * 1024L)} MiB limit")
                    }
                    val stageDir = File(appContext.cacheDir, "elevated-text-stage-${UUID.randomUUID()}").apply { mkdirs() }
                    val staged = File(stageDir, canonFile.name.ifEmpty { "file" })
                    try {
                        val copied = if (eng is RootEngine) {
                            eng.stageFileForAppRead(canonFile, staged, MAX_TEXT_BYTES)
                        } else {
                            eng.copyInto(canonFile, staged)
                        }
                        if (!copied || !staged.isFile || !staged.canRead()) {
                            error("Cannot open elevated file")
                        }
                        staged.inputStream().use { ins -> readBounded(ins, MAX_TEXT_BYTES) }
                    } finally {
                        runCatching { deleteSingle(stageDir) }
                    }
                }
            } else {
                val volumes = runCatching { loadAppVolumes(appContext) }.getOrDefault(emptyList())
                val pfd = safBridge.openReadFdFor(canonFile, volumes) ?: error("Permission denied")
                ParcelFileDescriptor.AutoCloseInputStream(pfd).use { ins ->
                    readBounded(ins, MAX_TEXT_BYTES)
                }
            }
        }
        val mode = when {
            inCache -> TextAccessMode.SAF_READ_ONLY
            isRootPath -> TextAccessMode.ROOT_READ_ONLY
            canonFile.canWrite() -> TextAccessMode.LOCAL_WRITABLE
            isAndroidDataOrObbPath(canonFile.absolutePath) &&
                shizukuOnlyEngine(settings.elevationMode) != null &&
                canUseElevatedForPath(canonFile.absolutePath, write = true, settings.elevatedScopes) ->
                TextAccessMode.SHIZUKU_WRITABLE
            else -> TextAccessMode.SAF_READ_ONLY
        }
        val (charsetName, bomLen) = detectCharsetAndBom(bytes)
        return LoadedTextDocument(
            source = source.copy(path = canonFile.absolutePath, accessMode = mode),
            bytes = bytes,
            accessMode = mode,
            charsetName = charsetName,
            bomLength = bomLen,
            lineEnding = detectLineEnding(bytes, charsetName, bomLen),
            lastModifiedMillis = modifiedMillisForPath(canonFile.absolutePath)
        )
    }

    private fun loadUriDocument(source: TextDocumentSource.UriDocument): LoadedTextDocument {
        val uri = Uri.parse(source.uriString)
        val isOwnProvider = uri.authority.equals("${appContext.packageName}.provider", ignoreCase = true)
        if (isOwnProvider) {
            error("Internal provider URIs are not allowed")
        }
        if (!source.canWrite) {
            loadExternalEditableDocument(uri, source)?.let { return it }
        }
        val bytes = appContext.contentResolver.openInputStream(uri)?.use { readBounded(it, MAX_TEXT_BYTES) }
            ?: error("Cannot open URI")
        val mode = if (source.canWrite) TextAccessMode.LOCAL_WRITABLE else TextAccessMode.SAF_READ_ONLY
        val (charsetName, bomLen) = detectCharsetAndBom(bytes)
        return LoadedTextDocument(
            source = source,
            bytes = bytes,
            accessMode = mode,
            charsetName = charsetName,
            bomLength = bomLen,
            lineEnding = detectLineEnding(bytes, charsetName, bomLen)
        )
    }

    private fun loadExternalEditableDocument(
        uri: Uri,
        source: TextDocumentSource.UriDocument
    ): LoadedTextDocument? = runCatching {
        val (binding, bytes) = loadExternalEditBinding(uri) ?: return@runCatching null
        val bound = source.copy(displayName = File(binding.path).name)
        externalEditSessions.put(bound, binding)
        val (charsetName, bomLen) = detectCharsetAndBom(bytes)
        LoadedTextDocument(
            source = bound,
            bytes = bytes,
            accessMode = TextAccessMode.LOCAL_WRITABLE,
            charsetName = charsetName,
            bomLength = bomLen,
            lineEnding = detectLineEnding(bytes, charsetName, bomLen)
        )
    }.getOrNull()

    /**
     * Binds a read-granted document for in-place editing. The provider is classified before the
     * URI's item is looked at, so MediaStore URIs are edited only through the MediaStore route and
     * only providers with a supported verified-path behaviour use the path route.
     */
    private fun loadExternalEditBinding(uri: Uri): Pair<ExternalEditBinding, ByteArray>? {
        if (!hasIndependentSharedStorageWriteAccess()) return null
        val provider = resolveDocumentProvider(uri) ?: return null
        if (provider.role == ExternalProviderRole.UNSUPPORTED || !hasReadGrant(uri)) return null
        val loaded = when (provider.role) {
            ExternalProviderRole.MEDIA_STORE -> {
                val mediaId = ExternalLocalDocuments.mediaStoreFileItemId(
                    uri.authority,
                    uri.pathSegments,
                    uri.query,
                    uri.fragment
                ) ?: return null
                loadMediaStoreBinding(uri, mediaId)
            }
            ExternalProviderRole.VERIFIED_PATH -> loadLocalFileBinding(uri)
            ExternalProviderRole.UNSUPPORTED -> null
        } ?: return null
        return loaded.first.copy(provider = provider.identity) to loaded.second
    }

    private class ResolvedDocumentProvider(val identity: ExternalProviderIdentity, val role: ExternalProviderRole)

    private fun resolveDocumentProvider(uri: Uri): ResolvedDocumentProvider? {
        val authority = uri.authority ?: return null
        val provider = appContext.packageManager.resolveContentProvider(authority, 0) ?: return null
        val uid = provider.applicationInfo?.uid ?: return null
        if (provider.packageName == appContext.packageName) return null
        var role = ExternalLocalDocuments.providerRole(
            authority,
            uri.pathSegments,
            provider.authority,
            provider.packageName,
            isSystemDocumentProvider(provider),
            currentUserId(),
            Build.VERSION.SDK_INT
        )
        if (role == ExternalProviderRole.UNSUPPORTED &&
            '@' !in authority &&
            provider.authority?.split(';')?.contains(ExternalLocalDocuments.MEDIA_STORE_AUTHORITY) != true &&
            isFixturePathProvider(provider)
        ) {
            role = ExternalProviderRole.VERIFIED_PATH
        }
        return ResolvedDocumentProvider(ExternalProviderIdentity(authority, provider.packageName, uid), role)
    }

    private fun hasReadGrant(uri: Uri): Boolean =
        appContext.checkUriPermission(
            uri,
            Process.myPid(),
            Process.myUid(),
            Intent.FLAG_GRANT_READ_URI_PERMISSION
        ) == PackageManager.PERMISSION_GRANTED

    private fun currentUserId(): Int = Process.myUid() / PER_USER_UID_RANGE

    private fun loadLocalFileBinding(uri: Uri): Pair<ExternalEditBinding, ByteArray>? {
        val pfd = appContext.contentResolver.openFileDescriptor(uri, "r") ?: return null
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { ins ->
            val before = regularIdentity(Os.fstat(pfd.fileDescriptor)) ?: return null
            val path = verifiedSharedStoragePath(pfd, before) ?: return null
            val parent = directoryIdentity(File(path).parent ?: return null) ?: return null
            val content = readBounded(ins, MAX_TEXT_BYTES)
            val after = regularIdentity(Os.fstat(pfd.fileDescriptor))
            if (after != before || content.size.toLong() != before.size || pathIdentity(path) != before) {
                content.fill(0)
                return null
            }
            ExternalEditBinding(
                ExternalEditRoute.LOCAL_FILE,
                path,
                before,
                ExternalLocalDocuments.sha256(content),
                parentIdentity = parent
            ) to content
        }
    }

    /**
     * Binds an indexed MediaStore document. Nothing here opens it for writing: a writable open can
     * create the file again, so it happens only when the user saves.
     */
    private fun loadMediaStoreBinding(uri: Uri, itemId: Long): Pair<ExternalEditBinding, ByteArray>? {
        val path = mediaStoreDocumentPath(uri, itemId) ?: return null
        if (!isPermittedExternalTarget(path)) return null
        val pfd = appContext.contentResolver.openFileDescriptor(uri, "r") ?: return null
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { ins ->
            val before = regularIdentity(Os.fstat(pfd.fileDescriptor)) ?: return null
            if (mediaStoreDescriptorPath(pfd, before) != path) return null
            val content = readBounded(ins, MAX_TEXT_BYTES)
            val after = regularIdentity(Os.fstat(pfd.fileDescriptor))
            if (after != before || content.size.toLong() != before.size) {
                content.fill(0)
                return null
            }
            ExternalEditBinding(
                ExternalEditRoute.MEDIA_STORE,
                path,
                before,
                ExternalLocalDocuments.sha256(content),
                itemId
            ) to content
        }
    }

    /**
     * Replaces a verified path document. The replacement is staged and synced first; then the
     * grant, the provider descriptor, the parent directory and the target's identity and contents
     * are checked once more right before the rename. Another app can still change the target
     * between that final check and the rename; no filesystem call here makes the rename conditional.
     */
    private fun saveVerifiedLocalDocument(
        uri: Uri,
        binding: ExternalEditBinding,
        bytes: ByteArray
    ): ExternalEditBinding {
        requireExternalSaveAccess(uri, binding)
        val target = File(binding.path)
        val parent = target.parentFile ?: throw changed()
        if (directoryIdentity(parent.path)?.sameFileAs(binding.parentIdentity ?: throw changed()) != true) {
            throw changed()
        }
        val staged = runCatching { stageReplacement(target, bytes) }
            .getOrElse { throw ExternalSaveException(ExternalSaveException.Outcome.NO_ACCESS, it) }
        var committed = false
        try {
            hooks.beforeLocalCommitChecks(staged)
            requireExternalSaveAccess(uri, binding)
            val providerPfd = runCatching { appContext.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
                ?: throw if (pathIdentity(target.path) == null) changed() else ExternalSaveException(ExternalSaveException.Outcome.NO_ACCESS)
            providerPfd.use { pfd ->
                val current = regularIdentity(Os.fstat(pfd.fileDescriptor))
                if (current == null ||
                    !current.sameFileAs(binding.identity) ||
                    verifiedSharedStoragePath(pfd, current) != binding.path
                ) {
                    throw changed()
                }
            }
            if (directoryIdentity(parent.path)?.sameFileAs(binding.parentIdentity) != true) throw changed()
            if (!target.canWrite() || !parent.canWrite()) throw ExternalSaveException(ExternalSaveException.Outcome.NO_ACCESS)
            val disk = readFileExactly(target, binding.identity) ?: throw changed()
            try {
                if (ExternalLocalDocuments.sha256(disk) != binding.contentSha256) throw changed()
            } finally {
                disk.fill(0)
            }
            committed = commitReplacement(staged, target)
            if (!committed) throw ExternalSaveException(ExternalSaveException.Outcome.NO_ACCESS)
        } finally {
            if (!committed) runCatching { staged.delete() }
        }
        val expectedSha = ExternalLocalDocuments.sha256(bytes)
        val written = runCatching { pathIdentity(target.path) }.getOrNull()
        val content = written?.let { readFileExactly(target, it) }
        try {
            if (written == null || content == null ||
                written.device != binding.identity.device ||
                ExternalLocalDocuments.sha256(content) != expectedSha
            ) {
                throw ExternalSaveException(ExternalSaveException.Outcome.UNVERIFIED)
            }
        } finally {
            content?.fill(0)
        }
        return binding.copy(identity = written, contentSha256 = expectedSha)
    }

    /**
     * Writes a MediaStore document in place through a provider descriptor. The descriptor is opened
     * for writing only here, after a read-only check that the bound file is still there: every
     * writable open mode can create the file. On Android 11 a file deleted through its path can keep
     * its row, so a deletion between that check and the writable open can still leave a new empty
     * file; the identity check then refuses to write into it.
     */
    private fun saveVerifiedMediaStoreDocument(
        uri: Uri,
        binding: ExternalEditBinding,
        bytes: ByteArray
    ): ExternalEditBinding {
        requireExternalSaveAccess(uri, binding)
        if (mediaStoreDocumentPath(uri, binding.mediaId) != binding.path ||
            !isSameMediaStoreFile(uri, binding)
        ) {
            throw changed()
        }
        hooks.beforeProviderWriteOpen()
        val pfd = runCatching { appContext.contentResolver.openFileDescriptor(uri, "rw") }.getOrNull()
            ?: throw ExternalSaveException(ExternalSaveException.Outcome.NO_ACCESS)
        var writeStarted = false
        try {
            val current = regularIdentity(Os.fstat(pfd.fileDescriptor))
            if (current == null ||
                current != binding.identity ||
                mediaStoreDescriptorPath(pfd, current) != binding.path
            ) {
                throw changed()
            }
            val disk = ExternalLocalDocuments.readExactly(current.size, MAX_TEXT_BYTES) { buf, off, len, pos ->
                Os.pread(pfd.fileDescriptor, buf, off, len, pos)
            } ?: throw changed()
            try {
                if (ExternalLocalDocuments.sha256(disk) != binding.contentSha256) throw changed()
                writeStarted = true
                ExternalLocalDocuments.overwriteInPlace(DescriptorFile(pfd.fileDescriptor), disk, bytes)
            } finally {
                disk.fill(0)
            }
            hooks.afterProviderWrite()
        } catch (e: ExternalSaveException) {
            runCatching { pfd.close() }
            throw e
        } catch (e: Exception) {
            runCatching { pfd.close() }
            throw ExternalSaveException(
                if (writeStarted) ExternalSaveException.Outcome.UNVERIFIED else ExternalSaveException.Outcome.NO_ACCESS,
                e
            )
        }
        runCatching { pfd.close() }
            .onFailure { throw ExternalSaveException(ExternalSaveException.Outcome.UNVERIFIED, it) }
        val expectedSha = ExternalLocalDocuments.sha256(bytes)
        val written = runCatching {
            appContext.contentResolver.openFileDescriptor(uri, "r")?.use { check ->
                val identity = regularIdentity(Os.fstat(check.fileDescriptor))
                    ?.takeIf { it.sameFileAs(binding.identity) && mediaStoreDescriptorPath(check, it) == binding.path }
                    ?: return@use null
                val content = ExternalLocalDocuments.readExactly(identity.size, MAX_TEXT_BYTES) { buf, off, len, pos ->
                    Os.pread(check.fileDescriptor, buf, off, len, pos)
                } ?: return@use null
                try {
                    identity.takeIf { ExternalLocalDocuments.sha256(content) == expectedSha }
                } finally {
                    content.fill(0)
                }
            }
        }.getOrNull() ?: throw ExternalSaveException(ExternalSaveException.Outcome.UNVERIFIED)
        return binding.copy(identity = written, contentSha256 = expectedSha)
    }

    private fun changed() = ExternalSaveException(ExternalSaveException.Outcome.CHANGED)

    private fun externalSaveMessage(outcome: ExternalSaveException.Outcome): String =
        appContext.getString(
            when (outcome) {
                ExternalSaveException.Outcome.CHANGED -> R.string.data_text_save_changed
                ExternalSaveException.Outcome.NO_ACCESS -> R.string.data_text_save_no_access
                ExternalSaveException.Outcome.TOO_LARGE -> R.string.data_text_save_too_large
                ExternalSaveException.Outcome.ROLLED_BACK -> R.string.data_text_save_rolled_back
                ExternalSaveException.Outcome.UNVERIFIED -> R.string.data_text_save_unverified
                ExternalSaveException.Outcome.REOPEN_REQUIRED -> R.string.data_text_save_reopen
            }
        )

    /**
     * Shared storage access, a live read grant, and the same provider (package and UID) in the same
     * role as when the document was opened.
     */
    private fun requireExternalSaveAccess(uri: Uri, binding: ExternalEditBinding) {
        if (!hasIndependentSharedStorageWriteAccess()) throw ExternalSaveException(ExternalSaveException.Outcome.NO_ACCESS)
        if (binding.route == ExternalEditRoute.MEDIA_STORE &&
            Build.VERSION.SDK_INT < ExternalLocalDocuments.MIN_MEDIA_STORE_EDIT_SDK
        ) {
            throw ExternalSaveException(ExternalSaveException.Outcome.NO_ACCESS)
        }
        val expectedRole = when (binding.route) {
            ExternalEditRoute.MEDIA_STORE -> ExternalProviderRole.MEDIA_STORE
            ExternalEditRoute.LOCAL_FILE -> ExternalProviderRole.VERIFIED_PATH
        }
        val provider = resolveDocumentProvider(uri)
        if (provider == null || provider.role != expectedRole || provider.identity != binding.provider || !hasReadGrant(uri)) {
            throw ExternalSaveException(ExternalSaveException.Outcome.NO_ACCESS)
        }
    }

    private fun mediaStoreDocumentPath(uri: Uri, itemId: Long): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.VOLUME_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.IS_PENDING,
            MediaStore.MediaColumns.IS_TRASHED,
            MediaStore.Files.FileColumns.MEDIA_TYPE
        )
        val row = appContext.contentResolver.query(uri, projection, null, null, null)?.use { c ->
            if (c.count != 1 || !c.moveToFirst()) return null
            MediaStoreRow(
                id = c.getLong(0),
                volumeName = c.getString(1),
                relativePath = c.getString(2),
                displayName = c.getString(3),
                dataPath = c.getString(4),
                isPending = c.getInt(5) != 0,
                isTrashed = c.getInt(6) != 0,
                mediaType = c.getInt(7)
            )
        } ?: return null
        val primaryRoot = Environment.getExternalStorageDirectory().absolutePath
        return ExternalLocalDocuments.mediaStoreDocumentPath(row, itemId, primaryRoot)
    }

    /**
     * Every writable open mode also creates the file, and Android 11 can keep the row of a file
     * removed through its path, so confirm with a read-only open that the bound file still exists
     * before opening it for writing.
     */
    private fun isSameMediaStoreFile(uri: Uri, binding: ExternalEditBinding): Boolean =
        runCatching {
            appContext.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                val identity = regularIdentity(Os.fstat(pfd.fileDescriptor))
                identity?.sameFileAs(binding.identity) == true && mediaStoreDescriptorPath(pfd, identity) == binding.path
            } == true
        }.getOrDefault(false)

    private fun descriptorSharedStoragePath(pfd: ParcelFileDescriptor): String? {
        val link = runCatching { Os.readlink("/proc/self/fd/${pfd.fd}") }.getOrNull() ?: return null
        val primaryRoot = Environment.getExternalStorageDirectory().absolutePath
        return ExternalLocalDocuments.sharedStoragePath(link, primaryRoot)
    }

    /**
     * The shared-storage path of a descriptor MediaProvider opened, for the load and every save
     * check. A link through the provider's per-user FUSE view counts only if lstat of the mapped
     * path is the same file.
     */
    private fun mediaStoreDescriptorPath(pfd: ParcelFileDescriptor, descriptor: LocalFileIdentity): String? {
        val link = runCatching { Os.readlink("/proc/self/fd/${pfd.fd}") }.getOrNull() ?: return null
        val primaryRoot = Environment.getExternalStorageDirectory().absolutePath
        return ExternalLocalDocuments.verifiedMediaProviderPath(
            link,
            primaryRoot,
            currentUserId(),
            descriptor,
            ::pathIdentity
        )
    }

    private fun isPermittedExternalTarget(path: String): Boolean {
        val file = File(path)
        if (canonicalOrNull(file)?.absolutePath != path) return false
        return !isOwnPrivatePath(path) && !isInsideCacheDir(file) && !isAndroidSystemPath(path)
    }

    private class DescriptorFile(private val fd: FileDescriptor) : PositionalFile {
        override fun write(bytes: ByteArray, offset: Int, count: Int, position: Long): Int =
            Os.pwrite(fd, bytes, offset, count, position)

        override fun truncate(length: Long) = Os.ftruncate(fd, length)

        override fun sync() = Os.fsync(fd)
    }

    private fun hasIndependentSharedStorageWriteAccess(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()

    private fun verifiedSharedStoragePath(pfd: ParcelFileDescriptor, descriptor: LocalFileIdentity): String? {
        val path = descriptorSharedStoragePath(pfd) ?: return null
        if (!isPermittedExternalTarget(path)) return null
        val file = File(path)
        val atPath = pathIdentity(path) ?: return null
        if (!atPath.sameFileAs(descriptor)) return null
        if (!file.canWrite() || file.parentFile?.canWrite() != true) return null
        return path
    }

    private fun regularIdentity(stat: StructStat): LocalFileIdentity? =
        if (OsConstants.S_ISREG(stat.st_mode)) ExternalLocalDocuments.identityOf(stat) else null

    private fun pathIdentity(path: String): LocalFileIdentity? =
        runCatching { regularIdentity(Os.lstat(path)) }.getOrNull()

    private fun directoryIdentity(path: String): LocalFileIdentity? =
        runCatching {
            Os.lstat(path).takeIf { OsConstants.S_ISDIR(it.st_mode) }?.let(ExternalLocalDocuments::identityOf)
        }.getOrNull()

    /**
     * The contents of [file] if it is still the regular file [expected] (device, inode, size and
     * modification time compared before anything is read), reading no more than its size.
     */
    private fun readFileExactly(file: File, expected: LocalFileIdentity): ByteArray? = runCatching {
        FileInputStream(file).use { ins ->
            if (regularIdentity(Os.fstat(ins.fd)) != expected) return@runCatching null
            if (pathIdentity(file.absolutePath) != expected) return@runCatching null
            val content = ExternalLocalDocuments.readExactly(expected.size, MAX_TEXT_BYTES) { buf, off, len, pos ->
                Os.pread(ins.fd, buf, off, len, pos)
            } ?: return@runCatching null
            if (regularIdentity(Os.fstat(ins.fd)) != expected) {
                content.fill(0)
                return@runCatching null
            }
            content
        }
    }.getOrNull()

    private fun readLocalWithIdentity(file: File, maxBytes: Long): Pair<LocalFileIdentity, ByteArray>? = runCatching {
        FileInputStream(file).use { ins ->
            val before = regularIdentity(Os.fstat(ins.fd)) ?: return@runCatching null
            if (pathIdentity(file.absolutePath)?.sameFileAs(before) != true) return@runCatching null
            val content = readBounded(ins, maxBytes)
            if (regularIdentity(Os.fstat(ins.fd)) != before || content.size.toLong() != before.size) {
                content.fill(0)
                return@runCatching null
            }
            before to content
        }
    }.getOrNull()

    private suspend fun shizukuOrElevatedReadFd(path: String): ParcelFileDescriptor? {
        val settings = settingsRepo.settings.first()
        val eng = elevationEngineFor(settings.elevationMode) ?: return null
        if (!canUseElevatedForPath(path, write = false, settings.elevatedScopes)) return null
        return eng.openReadFd(path)
    }

    private fun shizukuOnlyEngine(mode: String): ElevatedFS? = when (mode) {
        "shizuku" -> ShizukuEngine
        "nightzuku" -> NightzukuEngine
        else -> null
    }

    private suspend fun writeAtomicShizuku(shizuku: ElevatedFS, target: File, bytes: ByteArray) {
        val parent = target.parentFile
        if (parent != null) {
            val tmp = File(parent, ".${target.name}.${UUID.randomUUID()}.kt-tmp")
            val tmpPfd = shizuku.openCreateExclusiveFd(tmp.absolutePath)
            if (tmpPfd != null) {
                var moved = false
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(tmpPfd).use { out ->
                        out.write(bytes)
                        out.flush()
                        runCatching { out.fd.sync() }
                    }
                    moved = shizuku.replaceFile(tmp, target) || shizuku.rename(tmp, target)
                    if (moved) return
                } finally {
                    if (!moved) {
                        runCatching { shizuku.deleteRecursively(listOf(tmp)) }
                    }
                }
            }
        }
        val pfd = shizuku.openWriteFd(target.absolutePath)
            ?: error("Shizuku write descriptor unavailable")
        ParcelFileDescriptor.AutoCloseOutputStream(pfd).use { out ->
            out.write(bytes)
            out.flush()
        }
    }

    private fun readBounded(ins: InputStream, maxBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = ins.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) error("File exceeds ${maxBytes / (1024L * 1024L)} MiB limit")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun writeAtomicLocal(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: error("Missing parent directory")
        if (!parent.exists()) parent.mkdirs()
        val tmp = stageReplacement(target, bytes)
        var committed = false
        try {
            committed = commitReplacement(tmp, target)
            if (!committed) error("Failed to replace target file")
        } finally {
            if (!committed) {
                runCatching { tmp.delete() }
            }
        }
    }

    /** Writes and syncs [bytes] to a new temporary file beside [target], with [target]'s mode bits. */
    private fun stageReplacement(target: File, bytes: ByteArray): File {
        val parent = target.parentFile ?: error("Missing parent directory")
        val preservedMode = if (target.exists() && !Files.isSymbolicLink(target.toPath())) {
            runCatching { Os.stat(target.absolutePath).st_mode and 0x1FF }.getOrNull()
        } else {
            null
        }
        val tmp = File(parent, ".${target.name}.${UUID.randomUUID()}.kt-tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                runCatching { out.fd.sync() }
            }
            if (preservedMode != null) {
                runCatching { Os.chmod(tmp.absolutePath, preservedMode) }
            }
        } catch (e: Throwable) {
            runCatching { tmp.delete() }
            throw e
        }
        return tmp
    }

    /** Renames the staged [tmp] over [target] in one step where the filesystem allows it. */
    private fun commitReplacement(tmp: File, target: File): Boolean =
        runCatching {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            true
        }.getOrElse {
            tmp.renameTo(target)
        }

    private fun sanitizeFileName(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") {
            error("Invalid file name")
        }
        if (trimmed.indexOf('/') >= 0 || trimmed.indexOf('\\') >= 0 || trimmed.indexOf('\u0000') >= 0) {
            error("File name contains invalid characters")
        }
        return trimmed
    }

    private fun canonicalOrNull(file: File): File? =
        runCatching { file.canonicalFile }.getOrNull()

    private fun isOwnPrivatePath(canonicalPath: String): Boolean {
        val dataDir = runCatching { appContext.dataDir.canonicalPath }.getOrNull()
        if (dataDir != null && (canonicalPath == dataDir || canonicalPath.startsWith("$dataDir/"))) {
            return true
        }
        val pkg = appContext.packageName
        if (canonicalPath.startsWith("/data/data/$pkg") ||
            Regex("^/data/user/\\d+/$pkg(/|$)").containsMatchIn(canonicalPath)
        ) {
            return true
        }
        return false
    }

    private fun isInsideCacheDir(canonicalFile: File): Boolean {
        val cache = runCatching { appContext.cacheDir.canonicalFile }.getOrNull() ?: return false
        val p = canonicalFile.absolutePath
        val c = cache.absolutePath
        return p == c || p.startsWith("$c/")
    }

    private fun isAllowedStagedCacheFile(canonicalFile: File): Boolean {
        if (!isInsideCacheDir(canonicalFile)) return false
        val cache = runCatching { appContext.cacheDir.canonicalFile }.getOrNull() ?: return false
        val rel = canonicalFile.absolutePath.removePrefix(cache.absolutePath).removePrefix("/")
        if (rel.isEmpty()) return false
        val topSegment = rel.substringBefore('/')
        return topSegment == "incoming" ||
            topSegment == "open" ||
            topSegment.startsWith("explorer-") ||
            topSegment.startsWith("elevated-") ||
            topSegment.startsWith("saf-")
    }

    private companion object {
        const val MAX_TEXT_BYTES = 2L * 1024L * 1024L
        /** Android assigns each user a block of this many UIDs (UserHandle.PER_USER_RANGE). */
        const val PER_USER_UID_RANGE = 100_000
        const val MAX_ARCHIVE_STAGE_BYTES = 512L * 1024L * 1024L
    }
}

internal fun detectCharsetAndBom(bytes: ByteArray): Pair<String, Int> {
    if (bytes.size >= 3 &&
        bytes[0] == 0xEF.toByte() &&
        bytes[1] == 0xBB.toByte() &&
        bytes[2] == 0xBF.toByte()
    ) {
        return "UTF-8" to 3
    }
    if (bytes.size >= 2) {
        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return "UTF-16LE" to 2
        }
        if (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return "UTF-16BE" to 2
        }
    }
    return "UTF-8" to 0
}

internal fun detectLineEnding(bytes: ByteArray, charsetName: String = "UTF-8", bomLength: Int = 0): LineEnding {
    val start = bomLength.coerceIn(0, bytes.size)
    val avail = bytes.size - start
    if (avail <= 0) return LineEnding.LF
    val isUtf16 = charsetName.startsWith("UTF-16", ignoreCase = true)
    var sampleLen = minOf(avail, 64 * 1024)
    if (isUtf16 && (sampleLen and 1) != 0) sampleLen--
    if (sampleLen <= 0) return LineEnding.LF
    val charset = runCatching { Charset.forName(charsetName) }.getOrElse { Charsets.UTF_8 }
    val text = String(bytes, start, sampleLen, charset)
    var crlf = 0
    var lfOnly = 0
    var i = 0
    while (i < text.length) {
        val ch = text[i]
        if (ch == '\r') {
            if (i + 1 < text.length && text[i + 1] == '\n') {
                crlf++
                i += 2
                continue
            }
        } else if (ch == '\n') {
            lfOnly++
        }
        i++
    }
    return if (crlf > lfOnly) LineEnding.CRLF else LineEnding.LF
}

internal fun isSystemDocumentProvider(provider: ProviderInfo): Boolean =
    (provider.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM != 0
