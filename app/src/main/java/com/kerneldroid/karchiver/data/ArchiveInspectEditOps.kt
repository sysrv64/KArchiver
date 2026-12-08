package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import com.kerneldroid.karchiver.data.elevation.elevatedUidFor
import com.kerneldroid.karchiver.data.elevation.requireCaps
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal suspend fun FileSystemRepository.previewArchiveImpl(
    archive: File,
    password: String?,
    elevated: ElevatedFS?,
    elevationMode: String
): Result<PreviewListing> = withContext(Dispatchers.IO) {
    runCatching {
        normalPreview(archive, password)
    }.recoverCatching { e ->
        if (isNonRetryableArchiveError(e)) throw e
        tryPfdPreview(archive, password)?.let { return@recoverCatching it }
        val eng = elevated ?: throw e
        if (archive.canRead()) throw e
        previewElevated(archive, password, eng, elevationMode).getOrThrow()
    }
}

private suspend fun FileSystemRepository.tryPfdPreview(archive: File, password: String?): PreviewListing? {
    if (!safAutoFallback) return null
    val bridge = safBridge ?: return null
    if (!RustBridge.isLoaded()) return null
    val archiveReadable = try { archive.canRead() } catch (_: Exception) { false }
    if (archiveReadable) return null
    val pfd = bridge.openReadFdFor(archive, safVolumes) ?: return null
    return try {
        val json = if (password.isNullOrEmpty()) {
            RustBridge.listArchiveDetailedFd(pfd.fd, archive.name)
        } else {
            withWipedPassword(password) { RustBridge.listArchiveDetailedWithPasswordFd(pfd.fd, it, archive.name) }
        }
        parsePreviewJson(json)
    } catch (e: Exception) {
        if (isNonRetryableArchiveError(e)) throw e
        null
    } finally {
        closeQuietly(pfd)
    }
}

private fun normalPreview(archive: File, password: String?): PreviewListing {
    if (!RustBridge.isLoaded()) {
        return fallbackPreview(archive)
    }
    val json = if (password.isNullOrEmpty()) {
        RustBridge.listArchiveDetailed(archive.absolutePath)
    } else {
        withWipedPassword(password) { RustBridge.listArchiveDetailedWithPassword(archive.absolutePath, it) }
    }
    return parsePreviewJson(json)
}

private suspend fun FileSystemRepository.previewElevated(
    archive: File,
    password: String?,
    eng: ElevatedFS,
    mode: String
): Result<PreviewListing> {
    return try {
        if (!canUseElevatedForPath(archive.absolutePath, write = false)) {
            error("Elevated read access is disabled for this path")
        }
        requireCaps(archive, mode, elevatedUidFor(eng))
        if (!RustBridge.isLoaded()) error("Native engine required")
        val pfd = eng.openReadFd(archive.absolutePath)
        var fdOut: PreviewListing? = null
        if (pfd != null) {
            try {
                val json = if (password.isNullOrEmpty()) {
                    RustBridge.listArchiveDetailedFd(pfd.fd, archive.name)
                } else {
                    withWipedPassword(password) { RustBridge.listArchiveDetailedWithPasswordFd(pfd.fd, it, archive.name) }
                }
                fdOut = parsePreviewJson(json)
            } catch (e: Exception) {
                if (isNonRetryableArchiveError(e)) throw e
            } finally {
                closeQuietly(pfd)
            }
        }
        val out: PreviewListing = fdOut ?: run {
            val tmp = tempDir ?: error("No temp dir")
            tmp.mkdirs()
            val staged = File(tmp, "elevated-" + UUID.randomUUID() + "-" + archive.name)
            if (!eng.copyInto(archive, staged)) error("Cannot read file")
            try {
                normalPreview(staged, password)
            } finally {
                runCatching { staged.delete() }
            }
        }
        Result.success(out)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }
}

internal suspend fun FileSystemRepository.searchArchiveContentImpl(
    archive: File,
    needle: String,
    caseSensitive: Boolean,
    maxBytes: Long,
    elevated: ElevatedFS?
): Result<List<ArchiveContentMatch>> = withContext(Dispatchers.IO) {
    runCatching {
        normalSearchArchiveContent(archive, needle, caseSensitive, maxBytes)
    }.recoverCatching { e ->
        if (isNonRetryableArchiveError(e)) throw e
        tryPfdSearchArchiveContent(archive, needle, caseSensitive, maxBytes)?.let { return@recoverCatching it }
        val eng = elevated ?: throw e
        if (archive.canRead() || !canUseElevatedForPath(archive.absolutePath, write = false)) throw e
        if (!RustBridge.isLoaded()) throw e
        val pfd = eng.openReadFd(archive.absolutePath)
        if (pfd != null) {
            try {
                return@recoverCatching parseSearchJson(
                    withWipedPassword("") { RustBridge.searchArchiveContentFd(pfd.fd, needle, caseSensitive, maxBytes, it, archive.name) }
                )
            } catch (fdErr: Exception) {
                if (isNonRetryableArchiveError(fdErr)) throw fdErr
            } finally {
                closeQuietly(pfd)
            }
        }
        val tmp = tempDir ?: throw e
        tmp.mkdirs()
        val staged = File(tmp, "elevated-search-" + UUID.randomUUID() + "-" + archive.name)
        if (!eng.copyInto(archive, staged)) throw e
        try {
            normalSearchArchiveContent(staged, needle, caseSensitive, maxBytes)
        } finally {
            runCatching { staged.delete() }
        }
    }
}

private fun normalSearchArchiveContent(
    archive: File,
    needle: String,
    caseSensitive: Boolean,
    maxBytes: Long
): List<ArchiveContentMatch> {
    if (!RustBridge.isLoaded()) error("Native engine required")
    val json = withWipedPassword("") { RustBridge.searchArchiveContent(archive.absolutePath, needle, caseSensitive, maxBytes, it) }
    return parseSearchJson(json)
}

private suspend fun FileSystemRepository.tryPfdSearchArchiveContent(
    archive: File,
    needle: String,
    caseSensitive: Boolean,
    maxBytes: Long
): List<ArchiveContentMatch>? {
    if (!safAutoFallback) return null
    val bridge = safBridge ?: return null
    if (!RustBridge.isLoaded()) return null
    val archiveReadable = try { archive.canRead() } catch (_: Exception) { false }
    if (archiveReadable) return null
    val pfd = bridge.openReadFdFor(archive, safVolumes) ?: return null
    return try {
        parseSearchJson(withWipedPassword("") { RustBridge.searchArchiveContentFd(pfd.fd, needle, caseSensitive, maxBytes, it, archive.name) })
    } catch (e: Exception) {
        if (isNonRetryableArchiveError(e)) throw e
        null
    } finally {
        closeQuietly(pfd)
    }
}

internal suspend fun FileSystemRepository.testArchiveImpl(
    archive: File,
    password: String?,
    elevated: ElevatedFS?,
    elevationMode: String,
    taskId: Long
): Result<TestReport> = withContext(Dispatchers.IO) {
    runCatching {
        normalTest(archive, password, taskId)
    }.recoverCatching { e ->
        if (isNonRetryableArchiveError(e)) throw e
        tryPfdTest(archive, password, taskId)?.let { return@recoverCatching it }
        val eng = elevated ?: throw e
        if (archive.canRead()) throw e
        testElevated(archive, password, eng, elevationMode, taskId).getOrThrow()
    }
}

private suspend fun FileSystemRepository.tryPfdTest(archive: File, password: String?, taskId: Long = 0L): TestReport? {
    if (!safAutoFallback) return null
    val bridge = safBridge ?: return null
    if (!RustBridge.isLoaded()) return null
    val archiveReadable = try { archive.canRead() } catch (_: Exception) { false }
    if (archiveReadable) return null
    val pfd = bridge.openReadFdFor(archive, safVolumes) ?: return null
    return try {
        val json = if (password.isNullOrEmpty()) {
            RustBridge.testArchiveFd(taskId, pfd.fd, archive.name)
        } else {
            withWipedPassword(password) { RustBridge.testArchiveWithPasswordFd(taskId, pfd.fd, it, archive.name) }
        }
        parseTestJson(json)
    } catch (e: Exception) {
        if (isNonRetryableArchiveError(e)) throw e
        null
    } finally {
        closeQuietly(pfd)
    }
}

private fun normalTest(archive: File, password: String?, taskId: Long = 0L): TestReport {
    if (!RustBridge.isLoaded()) {
        return fallbackTest(archive)
    }
    val json = if (password.isNullOrEmpty()) {
        RustBridge.testArchive(taskId, archive.absolutePath)
    } else {
        withWipedPassword(password) { RustBridge.testArchiveWithPassword(taskId, archive.absolutePath, it) }
    }
    return parseTestJson(json)
}

private suspend fun FileSystemRepository.testElevated(
    archive: File,
    password: String?,
    eng: ElevatedFS,
    mode: String,
    taskId: Long = 0L
): Result<TestReport> {
    return try {
        if (!canUseElevatedForPath(archive.absolutePath, write = false)) {
            error("Elevated read access is disabled for this path")
        }
        requireCaps(archive, mode, elevatedUidFor(eng))
        if (!RustBridge.isLoaded()) error("Native engine required")
        val pfd = eng.openReadFd(archive.absolutePath)
        var fdOut: TestReport? = null
        if (pfd != null) {
            try {
                val json = if (password.isNullOrEmpty()) {
                    RustBridge.testArchiveFd(taskId, pfd.fd, archive.name)
                } else {
                    withWipedPassword(password) { RustBridge.testArchiveWithPasswordFd(taskId, pfd.fd, it, archive.name) }
                }
                fdOut = parseTestJson(json)
            } catch (e: Exception) {
                if (isNonRetryableArchiveError(e)) throw e
            } finally {
                closeQuietly(pfd)
            }
        }
        val out: TestReport = fdOut ?: run {
            val tmp = tempDir ?: error("No temp dir")
            tmp.mkdirs()
            val staged = File(tmp, "elevated-" + UUID.randomUUID() + "-" + archive.name)
            if (!eng.copyInto(archive, staged)) error("Cannot read file")
            try {
                normalTest(staged, password, taskId)
            } finally {
                runCatching { staged.delete() }
            }
        }
        Result.success(out)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }
}

internal suspend fun FileSystemRepository.deleteArchiveEntriesImpl(
    archive: File,
    names: List<String>,
    password: String?
): Result<Unit> = withContext(Dispatchers.IO) {
    if (names.isEmpty()) return@withContext Result.success(Unit)
    runCatching {
        if (!archive.isFile || !archive.canWrite()) error("Editing requires a writable local file")
        if (isRarArchive(archive)) error("Editing RAR archives is not supported")
        if (password.isNullOrEmpty()) {
            RustBridge.deleteArchiveEntries(archive.absolutePath, names.toTypedArray())
        } else {
            withWipedPassword(password) { RustBridge.deleteArchiveEntriesWithPassword(archive.absolutePath, names.toTypedArray(), it) }
        }
    }
}

internal suspend fun FileSystemRepository.renameArchiveEntryImpl(
    archive: File,
    from: String,
    to: String,
    password: String?
): Result<Unit> = withContext(Dispatchers.IO) {
    runCatching {
        if (!archive.isFile || !archive.canWrite()) error("Editing requires a writable local file")
        if (isRarArchive(archive)) error("Editing RAR archives is not supported")
        if (password.isNullOrEmpty()) {
            RustBridge.renameArchiveEntry(archive.absolutePath, from, to)
        } else {
            withWipedPassword(password) { RustBridge.renameArchiveEntryWithPassword(archive.absolutePath, from, to, it) }
        }
    }
}

internal suspend fun FileSystemRepository.addFilesToArchiveImpl(
    archive: File,
    sources: List<File>,
    destDir: String,
    password: String?
): Result<Unit> = withContext(Dispatchers.IO) {
    if (sources.isEmpty()) return@withContext Result.success(Unit)
    runCatching {
        if (!archive.isFile || !archive.canWrite()) error("Editing requires a writable local file")
        if (isRarArchive(archive)) error("Editing RAR archives is not supported")
        val srcPaths = sources.map { it.absolutePath }.toTypedArray()
        if (password.isNullOrEmpty()) {
            RustBridge.addFilesToArchive(archive.absolutePath, srcPaths, destDir)
        } else {
            withWipedPassword(password) { RustBridge.addFilesToArchiveWithPassword(archive.absolutePath, srcPaths, destDir, it) }
        }
    }
}

internal suspend fun FileSystemRepository.setArchiveEntryMetaImpl(
    archive: File,
    entryName: String,
    modifiedMillis: Long,
    mode: Int,
    password: String?
): Result<Unit> = withContext(Dispatchers.IO) {
    runCatching {
        if (isRarArchive(archive)) error("Editing RAR archives is not supported")
        if (!archive.isFile || !archive.canWrite()) error("Editing requires a writable local file")
        withWipedPassword(password.orEmpty()) {
            RustBridge.setArchiveEntryMeta(archive.absolutePath, entryName, modifiedMillis, mode, it)
        }
    }.recoverCatching { e ->
        if (isNonRetryableArchiveError(e)) throw e
        if (trySafSetArchiveEntryMeta(archive, entryName, modifiedMillis, mode, password)) return@recoverCatching
        throw e
    }
}

private suspend fun FileSystemRepository.trySafSetArchiveEntryMeta(
    archive: File,
    entryName: String,
    modifiedMillis: Long,
    mode: Int,
    password: String?
): Boolean {
    if (!safAutoFallback) return false
    val bridge = safBridge ?: return false
    val tmp = tempDir ?: return false
    val parent = archive.parentFile ?: return false
    if (!RustBridge.isLoaded()) return false
    val staging = File(tmp, "saf-meta-" + UUID.randomUUID()).apply { mkdirs() }
    return try {
        val staged = bridge.stageArchiveIn(archive, safVolumes, staging) ?: return false
        withWipedPassword(password.orEmpty()) {
            RustBridge.setArchiveEntryMeta(staged.absolutePath, entryName, modifiedMillis, mode, it)
        }
        bridge.copyInTree(listOf(CopyItem(staged, archive.name)), parent, false, safVolumes)
    } catch (e: Exception) {
        if (isNonRetryableArchiveError(e)) throw e
        false
    } finally {
        runCatching { staging.deleteRecursively() }
    }
}

private fun parseSearchJson(json: String): List<ArchiveContentMatch> {
    val root = org.json.JSONObject(json)
    val array = root.optJSONArray("matches") ?: org.json.JSONArray()
    val matches = ArrayList<ArchiveContentMatch>(array.length())
    for (i in 0 until array.length()) {
        val o = array.getJSONObject(i)
        matches.add(
            ArchiveContentMatch(
                name = o.optString("name", ""),
                line = o.optInt("line", 0),
                snippet = o.optString("snippet", "")
            )
        )
    }
    return matches
}

private fun parseTestJson(json: String): TestReport {
    val root = org.json.JSONObject(json)
    val array = root.optJSONArray("failures") ?: org.json.JSONArray()
    val failures = ArrayList<TestFailure>(array.length())
    for (i in 0 until array.length()) {
        val o = array.getJSONObject(i)
        failures.add(
            TestFailure(
                name = o.optString("name", ""),
                reason = o.optString("reason", "")
            )
        )
    }
    return TestReport(
        entries = root.optInt("entries", 0),
        totalSize = root.optLong("totalSize", 0L),
        failures = failures,
        passwordRequired = root.optBoolean("passwordRequired", false)
    )
}

private fun parsePreviewJson(json: String): PreviewListing {
    val root = org.json.JSONObject(json)
    val encrypted = root.optBoolean("encrypted", false)
    val array = root.optJSONArray("entries") ?: org.json.JSONArray()
    val entries = ArrayList<PreviewEntry>(array.length())
    for (i in 0 until array.length()) {
        val o = array.getJSONObject(i)
        entries.add(
            PreviewEntry(
                name = o.optString("name", ""),
                size = o.optLong("size", 0L),
                isDir = o.optBoolean("isDir", false),
                encrypted = o.optBoolean("encrypted", false),
                modified = o.optLong("modified", 0L),
                mode = o.optInt("mode", 0)
            )
        )
    }
    return PreviewListing(entries = entries, encrypted = encrypted)
}

private fun fallbackTest(archive: File): TestReport {
    NativeFallback.report()
    val zip = java.util.zip.ZipFile(archive)
    try {
        var total = 0L
        var count = 0
        val failures = ArrayList<TestFailure>()
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val e = entries.nextElement()
            count++
            if (e.isDirectory) continue
            try {
                zip.getInputStream(e).use { ins ->
                    val buf = ByteArray(8192)
                    var n = ins.read(buf)
                    while (n >= 0) {
                        total += n
                        n = ins.read(buf)
                    }
                }
            } catch (t: Throwable) {
                failures.add(TestFailure(name = e.name, reason = t.message ?: "Read failed"))
            }
        }
        return TestReport(entries = count, totalSize = total, failures = failures, passwordRequired = false)
    } finally {
        zip.close()
    }
}

private fun fallbackPreview(archive: File): PreviewListing {
    NativeFallback.report()
    val zip = java.util.zip.ZipFile(archive)
    try {
        val entries = zip.entries().asSequence().map { e ->
            PreviewEntry(
                name = e.name,
                size = if (e.isDirectory) 0L else e.size.coerceAtLeast(0L),
                isDir = e.isDirectory,
                encrypted = false,
                modified = e.time.coerceAtLeast(0L),
                mode = 0
            )
        }.sortedBy { it.name }.toList()
        return PreviewListing(entries = entries, encrypted = false)
    } finally {
        zip.close()
    }
}
