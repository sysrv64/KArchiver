package com.kerneldroid.karchiver.data


import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import com.kerneldroid.karchiver.data.elevation.elevatedUidFor
import com.kerneldroid.karchiver.data.elevation.requireCaps
import com.kerneldroid.karchiver.data.isolation.ArchiveInspectionOperation
import com.kerneldroid.karchiver.data.isolation.ArchiveInspectionPolicy
import com.kerneldroid.karchiver.data.isolation.ArchiveInspectionStatus
import com.kerneldroid.karchiver.data.isolation.IsolatedInspectionException
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal suspend fun FileSystemRepository.previewArchiveImpl(
    archive: File,
    password: CharArray?,
    elevated: ElevatedFS?,
    elevationMode: String
): Result<PreviewListing> = withContext(Dispatchers.IO) {
    if (isolatedArchiveInspectionEnabled()) {
        return@withContext runCatchingCancellable {
            inspectArchiveThroughAuthorizedRoute(archive, password, elevated, elevationMode)
        }
    }
    runCatching {
        normalPreview(archive, password)
    }.recoverCatching { e ->
        if (isNonRetryableArchiveError(e)) throw e
        tryPfdPreview(archive, password)?.let { return@recoverCatching it }
        val eng = elevated ?: throw e
        val isProtected = com.kerneldroid.karchiver.data.elevation.isAndroidDataOrObbPath(archive.absolutePath) ||
            com.kerneldroid.karchiver.data.elevation.isAndroidSystemPath(archive.absolutePath)
        if (archive.canRead() && !isProtected) throw e
        previewElevated(archive, password, eng, elevationMode).getOrThrow()
    }
}

private suspend fun FileSystemRepository.tryPfdPreview(archive: File, password: CharArray?): PreviewListing? {
    if (!safAutoFallback) return null
    val bridge = safBridge ?: return null
    if (!RustBridge.isLoaded()) return null
    val archiveReadable = try { archive.canRead() } catch (_: Exception) { false }
    if (archiveReadable) return null
    val pfd = bridge.openReadFdFor(archive, safVolumes) ?: return null
    return try {
        val json = if ((password == null || password.isEmpty())) {
            RustBridge.listArchiveDetailedFd(pfd.fd, archive.name)
        } else {
            withWipedPasswordChars(password) { RustBridge.listArchiveDetailedWithPasswordFd(pfd.fd, it, archive.name) }
        }
        parsePreviewJson(json)
    } catch (e: Exception) {
        if (isNonRetryableArchiveError(e)) throw e
        null
    } finally {
        closeQuietly(pfd)
    }
}

private fun normalPreview(archive: File, password: CharArray?): PreviewListing {
    if (!RustBridge.isLoaded()) {
        throw IllegalStateException(NATIVE_ENGINE_UNAVAILABLE)
    }
    val json = if ((password == null || password.isEmpty())) {
        RustBridge.listArchiveDetailed(archive.absolutePath)
    } else {
        withWipedPasswordChars(password) { RustBridge.listArchiveDetailedWithPassword(archive.absolutePath, it) }
    }
    return parsePreviewJson(json)
}

private suspend fun FileSystemRepository.previewElevated(
    archive: File,
    password: CharArray?,
    eng: ElevatedFS,
    mode: String
): Result<PreviewListing> {
    return try {
        if (!canUseElevatedForPath(archive.absolutePath, write = false)) {
            error("Elevated read access is disabled for this path")
        }
        requireCaps(archive, mode, elevatedUidFor(eng))
        if (!RustBridge.isLoaded()) throw IllegalStateException(NATIVE_ENGINE_UNAVAILABLE)
        val pfd = eng.openReadFd(archive.absolutePath)
        var fdOut: PreviewListing? = null
        if (pfd != null) {
            try {
                val json = if ((password == null || password.isEmpty())) {
                    RustBridge.listArchiveDetailedFd(pfd.fd, archive.name)
                } else {
                    withWipedPasswordChars(password) { RustBridge.listArchiveDetailedWithPasswordFd(pfd.fd, it, archive.name) }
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
            withArchiveInputSlot(tmp, archive.name) { staged ->
                if (!stageElevatedArchiveInput(eng, archive, staged)) error("Cannot read file")
                normalPreview(staged, password)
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
        val isProtected = com.kerneldroid.karchiver.data.elevation.isAndroidDataOrObbPath(archive.absolutePath) ||
            com.kerneldroid.karchiver.data.elevation.isAndroidSystemPath(archive.absolutePath)
        if ((archive.canRead() && !isProtected) || !canUseElevatedForPath(archive.absolutePath, write = false)) throw e
        if (!RustBridge.isLoaded()) throw e
        val pfd = eng.openReadFd(archive.absolutePath)
        if (pfd != null) {
            try {
                return@recoverCatching parseSearchJson(
                    withWipedPasswordChars(null) { RustBridge.searchArchiveContentFd(pfd.fd, needle, caseSensitive, maxBytes, it, archive.name) }
                )
            } catch (fdErr: Exception) {
                if (isNonRetryableArchiveError(fdErr)) throw fdErr
            } finally {
                closeQuietly(pfd)
            }
        }
        val tmp = tempDir ?: throw e
        withArchiveInputSlot(tmp, archive.name) { staged ->
            if (!stageElevatedArchiveInput(eng, archive, staged)) throw e
            normalSearchArchiveContent(staged, needle, caseSensitive, maxBytes)
        }
    }
}

private fun normalSearchArchiveContent(
    archive: File,
    needle: String,
    caseSensitive: Boolean,
    maxBytes: Long
): List<ArchiveContentMatch> {
    if (!RustBridge.isLoaded()) throw IllegalStateException(NATIVE_ENGINE_UNAVAILABLE)
    val json = withWipedPasswordChars(null) { RustBridge.searchArchiveContent(archive.absolutePath, needle, caseSensitive, maxBytes, it) }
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
        parseSearchJson(withWipedPasswordChars(null) { RustBridge.searchArchiveContentFd(pfd.fd, needle, caseSensitive, maxBytes, it, archive.name) })
    } catch (e: Exception) {
        if (isNonRetryableArchiveError(e)) throw e
        null
    } finally {
        closeQuietly(pfd)
    }
}

internal suspend fun FileSystemRepository.testArchiveImpl(
    archive: File,
    password: CharArray?,
    elevated: ElevatedFS?,
    elevationMode: String,
    taskId: Long
): Result<TestReport> = withContext(Dispatchers.IO) {
    if (isolatedArchiveInspectionEnabled()) {
        return@withContext runCatchingCancellable {
            workerTask(taskId) {
                verifyArchiveIsolated(archive, password, elevated, elevationMode)
            }
        }
    }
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

private suspend fun FileSystemRepository.tryPfdTest(archive: File, password: CharArray?, taskId: Long = 0L): TestReport? {
    if (!safAutoFallback) return null
    val bridge = safBridge ?: return null
    if (!RustBridge.isLoaded()) return null
    val archiveReadable = try { archive.canRead() } catch (_: Exception) { false }
    if (archiveReadable) return null
    val pfd = bridge.openReadFdFor(archive, safVolumes) ?: return null
    return try {
        val json = if ((password == null || password.isEmpty())) {
            RustBridge.testArchiveFd(taskId, pfd.fd, archive.name)
        } else {
            withWipedPasswordChars(password) { RustBridge.testArchiveWithPasswordFd(taskId, pfd.fd, it, archive.name) }
        }
        parseTestJson(json)
    } catch (e: Exception) {
        if (isNonRetryableArchiveError(e)) throw e
        null
    } finally {
        closeQuietly(pfd)
    }
}

private fun normalTest(archive: File, password: CharArray?, taskId: Long = 0L): TestReport {
    if (!RustBridge.isLoaded()) {
        throw IllegalStateException(NATIVE_ENGINE_UNAVAILABLE)
    }
    val json = if ((password == null || password.isEmpty())) {
        RustBridge.testArchive(taskId, archive.absolutePath)
    } else {
        withWipedPasswordChars(password) { RustBridge.testArchiveWithPassword(taskId, archive.absolutePath, it) }
    }
    return parseTestJson(json)
}

private suspend fun FileSystemRepository.testElevated(
    archive: File,
    password: CharArray?,
    eng: ElevatedFS,
    mode: String,
    taskId: Long = 0L
): Result<TestReport> {
    return try {
        if (!canUseElevatedForPath(archive.absolutePath, write = false)) {
            error("Elevated read access is disabled for this path")
        }
        requireCaps(archive, mode, elevatedUidFor(eng))
        if (!RustBridge.isLoaded()) throw IllegalStateException(NATIVE_ENGINE_UNAVAILABLE)
        val pfd = eng.openReadFd(archive.absolutePath)
        var fdOut: TestReport? = null
        if (pfd != null) {
            try {
                val json = if ((password == null || password.isEmpty())) {
                    RustBridge.testArchiveFd(taskId, pfd.fd, archive.name)
                } else {
                    withWipedPasswordChars(password) { RustBridge.testArchiveWithPasswordFd(taskId, pfd.fd, it, archive.name) }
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
            withArchiveInputSlot(tmp, archive.name) { staged ->
                if (!stageElevatedArchiveInput(eng, archive, staged)) error("Cannot read file")
                normalTest(staged, password, taskId)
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
    password: CharArray?,
    taskId: Long = 0L
): Result<Unit> = withContext(Dispatchers.IO) {
    if (names.isEmpty()) return@withContext Result.success(Unit)
    if (isolatedArchiveInspectionEnabled()) {
        return@withContext runCatchingCancellable {
            editArchiveIsolated(archive, password, taskId,
                org.json.JSONObject().put("op", "delete").put("names", org.json.JSONArray(names)))
        }
    }
    runCatching {
        if (!RustBridge.isLoaded()) throw IllegalStateException(NATIVE_ENGINE_UNAVAILABLE)
        if (!archive.isFile || !archive.canWrite()) error("Editing requires a writable local file")
        if (isRarArchive(archive)) error("Editing RAR archives is not supported")
        if (taskId > 0L) {
            withWipedPasswordChars(password) {
                RustBridge.deleteArchiveEntriesWithTask(taskId, archive.absolutePath, names.toTypedArray(), it)
            }
        } else if ((password == null || password.isEmpty())) {
            RustBridge.deleteArchiveEntries(archive.absolutePath, names.toTypedArray())
        } else {
            withWipedPasswordChars(password) { RustBridge.deleteArchiveEntriesWithPassword(archive.absolutePath, names.toTypedArray(), it) }
        }
    }
}

internal suspend fun FileSystemRepository.renameArchiveEntryImpl(
    archive: File,
    from: String,
    to: String,
    password: CharArray?,
    taskId: Long = 0L
): Result<Unit> = withContext(Dispatchers.IO) {
    if (isolatedArchiveInspectionEnabled()) {
        return@withContext runCatchingCancellable {
            if (from == to) return@runCatchingCancellable
            editArchiveIsolated(archive, password, taskId,
                org.json.JSONObject().put("op", "rename").put("from", from).put("to", to))
        }
    }
    runCatching {
        if (!RustBridge.isLoaded()) throw IllegalStateException(NATIVE_ENGINE_UNAVAILABLE)
        if (!archive.isFile || !archive.canWrite()) error("Editing requires a writable local file")
        if (isRarArchive(archive)) error("Editing RAR archives is not supported")
        if (taskId > 0L) {
            withWipedPasswordChars(password) {
                RustBridge.renameArchiveEntryWithTask(taskId, archive.absolutePath, from, to, it)
            }
        } else if ((password == null || password.isEmpty())) {
            RustBridge.renameArchiveEntry(archive.absolutePath, from, to)
        } else {
            withWipedPasswordChars(password) { RustBridge.renameArchiveEntryWithPassword(archive.absolutePath, from, to, it) }
        }
    }
}

internal suspend fun FileSystemRepository.addFilesToArchiveImpl(
    archive: File,
    sources: List<File>,
    destDir: String,
    password: CharArray?,
    taskId: Long = 0L
): Result<Unit> = withContext(Dispatchers.IO) {
    if (sources.isEmpty()) return@withContext Result.success(Unit)
    if (isolatedArchiveInspectionEnabled()) {
        return@withContext runCatchingCancellable {
            editArchiveIsolated(archive, password, taskId,
                org.json.JSONObject().put("op", "add"), sources, destDir)
        }
    }
    runCatching {
        if (!RustBridge.isLoaded()) throw IllegalStateException(NATIVE_ENGINE_UNAVAILABLE)
        if (!archive.isFile || !archive.canWrite()) error("Editing requires a writable local file")
        if (isRarArchive(archive)) error("Editing RAR archives is not supported")
        val srcPaths = sources.map { it.absolutePath }.toTypedArray()
        if (taskId > 0L) {
            withWipedPasswordChars(password) {
                RustBridge.addFilesToArchiveWithTask(taskId, archive.absolutePath, srcPaths, destDir, it)
            }
        } else if ((password == null || password.isEmpty())) {
            RustBridge.addFilesToArchive(archive.absolutePath, srcPaths, destDir)
        } else {
            withWipedPasswordChars(password) { RustBridge.addFilesToArchiveWithPassword(archive.absolutePath, srcPaths, destDir, it) }
        }
    }
}

internal suspend fun FileSystemRepository.setArchiveEntryMetaImpl(
    archive: File,
    entryName: String,
    modifiedMillis: Long,
    mode: Int,
    password: CharArray?,
    taskId: Long = 0L
): Result<Unit> = withContext(Dispatchers.IO) {
    if (isolatedArchiveInspectionEnabled()) {
        return@withContext runCatchingCancellable {
            if (modifiedMillis < 0 && mode < 0) return@runCatchingCancellable
            editArchiveIsolated(archive, password, taskId,
                org.json.JSONObject().put("op", "meta").put("name", entryName)
                    .put("modified", modifiedMillis).put("mode", mode))
        }
    }
    runCatching {
        if (!RustBridge.isLoaded()) throw IllegalStateException(NATIVE_ENGINE_UNAVAILABLE)
        if (isRarArchive(archive)) error("Editing RAR archives is not supported")
        if (!archive.isFile || !archive.canWrite()) error("Editing requires a writable local file")
        withWipedPasswordChars(password) {
            if (taskId > 0L) {
                RustBridge.setArchiveEntryMetaWithTask(taskId, archive.absolutePath, entryName, modifiedMillis, mode, it)
            } else {
                RustBridge.setArchiveEntryMeta(archive.absolutePath, entryName, modifiedMillis, mode, it)
            }
        }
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

/** A worker reply is advisory. Require the exact flat report schema before
 * exposing a result; missing/default fields must never mean verification OK. */
internal fun parseIsolatedTestReport(json: String): TestReport {
    try {
        require(json.length in 1..ArchiveInspectionOperation.MAX_VERIFY_REPORT_BYTES)
        val reader = PreviewJsonScanner(json, strictStrings = true)
        reader.expect('{')
        val seen = HashSet<String>(5)
        var ok: Boolean? = null
        var entries: Int? = null
        var totalSize: Long? = null
        var passwordRequired: Boolean? = null
        var failures: List<TestFailure>? = null
        while (!reader.consumeIf('}')) {
            val key = reader.readString()
            require(seen.add(key))
            reader.expect(':')
            when (key) {
                "ok" -> ok = reader.readRequiredBoolean()
                "entries" -> entries = reader.readRequiredNonNegativeLong().also {
                    require(it <= ArchiveInspectionPolicy.MAX_ENTRIES)
                }.toInt()
                "totalSize" -> totalSize = reader.readRequiredNonNegativeLong()
                "passwordRequired" -> passwordRequired = reader.readRequiredBoolean()
                "failures" -> {
                    val items = ArrayList<TestFailure>()
                    reader.expect('[')
                    if (!reader.consumeIf(']')) {
                        while (true) {
                            require(items.size < 1_000)
                            reader.expect('{')
                            var name: String? = null
                            var reason: String? = null
                            repeat(2) { index ->
                                val field = reader.readString()
                                reader.expect(':')
                                when (field) {
                                    "name" -> { require(name == null); name = reader.readString() }
                                    "reason" -> { require(reason == null); reason = reader.readString() }
                                    else -> error("Invalid verification field")
                                }
                                if (index == 0) reader.expect(',')
                            }
                            reader.expect('}')
                            items.add(TestFailure(requireNotNull(name), requireNotNull(reason)))
                            if (reader.consumeIf(']')) break
                            reader.expect(',')
                        }
                    }
                    failures = items
                }
                else -> error("Invalid verification field")
            }
            if (reader.consumeIf('}')) break
            reader.expect(',')
            // Do not accept a trailing comma.
            require(!reader.consumeIf('}'))
        }
        reader.requireEnd()
        require(seen.size == 5)
        val report = TestReport(requireNotNull(entries), requireNotNull(totalSize),
            requireNotNull(failures), requireNotNull(passwordRequired))
        require(ok == report.ok)
        require(report.totalSize <= ArchiveInspectionPolicy.MAX_TRANSACTION_BYTES)
        if (report.passwordRequired) throw IsolatedInspectionException(ArchiveInspectionStatus.PASSWORD_REQUIRED)
        return report
    } catch (typed: IsolatedInspectionException) {
        throw typed
    } catch (_: Exception) {
        throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
    }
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

internal fun parsePreviewJson(json: String): PreviewListing {
    var encrypted = false
    val entries = ArrayList<PreviewEntry>()
    val scanner = PreviewJsonScanner(json)
    scanner.expect('{')
    scanner.skipWs()
    if (!scanner.consumeIf('}')) {
        while (true) {
            val key = scanner.readString()
            scanner.expect(':')
            when (key) {
                "encrypted" -> encrypted = scanner.readBooleanOrDefault(false)
                "entries" -> scanner.readEntries(entries)
                else -> scanner.skipValue()
            }
            scanner.skipWs()
            if (scanner.consumeIf('}')) break
            scanner.expect(',')
        }
    }
    return PreviewListing(entries = entries, encrypted = encrypted)
}

/**
 * Pure-Kotlin streaming JSON scanner for [PreviewListing].
 * Avoids materializing intermediate DOM `JSONObject`/`JSONArray` trees on huge archives
 * and runs identically in JVM unit tests without `android.util.JsonReader` stubs.
 */
internal class PreviewJsonScanner(private val src: String, private val strictStrings: Boolean = false) {
    private var pos = 0
    private val len = src.length
    private val scratch = StringBuilder(64)

    fun skipWs() {
        while (pos < len) {
            when (src[pos]) {
                ' ', '\t', '\r', '\n' -> pos++
                else -> return
            }
        }
    }

    fun expect(ch: Char) {
        skipWs()
        if (pos >= len || src[pos] != ch) {
            throw IllegalArgumentException("Expected '$ch' at offset $pos")
        }
        pos++
    }

    fun consumeIf(ch: Char): Boolean {
        skipWs()
        if (pos < len && src[pos] == ch) {
            pos++
            return true
        }
        return false
    }

    fun readEntries(out: MutableList<PreviewEntry>) {
        skipWs()
        if (consumeLiteral("null")) return
        expect('[')
        skipWs()
        if (consumeIf(']')) return
        while (true) {
            skipWs()
            out.add(readEntry())
            skipWs()
            if (consumeIf(']')) break
            expect(',')
        }
    }

    private fun readEntry(): PreviewEntry {
        expect('{')
        var name = ""
        var size = 0L
        var isDir = false
        var encrypted = false
        var modified = 0L
        var mode = 0
        skipWs()
        if (!consumeIf('}')) {
            while (true) {
                val key = readString()
                expect(':')
                when (key) {
                    "name" -> name = readStringOrDefault("")
                    "size" -> size = readLongOrDefault(0L)
                    "isDir" -> isDir = readBooleanOrDefault(false)
                    "encrypted" -> encrypted = readBooleanOrDefault(false)
                    "modified" -> modified = readLongOrDefault(0L)
                    "mode" -> mode = readLongOrDefault(0L).toInt()
                    else -> skipValue()
                }
                skipWs()
                if (consumeIf('}')) break
                expect(',')
            }
        }
        return PreviewEntry(
            name = name,
            size = size,
            isDir = isDir,
            encrypted = encrypted,
            modified = modified,
            mode = mode
        )
    }

    fun readString(maxChars: Int = Int.MAX_VALUE): String {
        expect('"')
        scratch.setLength(0)
        while (pos < len) {
            val c = src[pos++]
            if (c == '"') return scratch.toString()
            require(scratch.length < maxChars)
            if (c == '\\') {
                if (pos >= len) throw IllegalArgumentException("Unterminated escape at offset $pos")
                val esc = src[pos++]
                when (esc) {
                    '"', '\\', '/' -> scratch.append(esc)
                    'b' -> scratch.append('\b')
                    'f' -> scratch.append('\u000C')
                    'n' -> scratch.append('\n')
                    'r' -> scratch.append('\r')
                    't' -> scratch.append('\t')
                    'u' -> {
                        if (pos + 4 > len) throw IllegalArgumentException("Truncated unicode escape at offset $pos")
                        var code = 0
                        for (i in 0 until 4) {
                            val h = src[pos++]
                            val digit = when (h) {
                                in '0'..'9' -> h - '0'
                                in 'a'..'f' -> h - 'a' + 10
                                in 'A'..'F' -> h - 'A' + 10
                                else -> throw IllegalArgumentException("Invalid hex digit '$h' at offset ${pos - 1}")
                            }
                            code = (code shl 4) or digit
                        }
                        scratch.append(code.toChar())
                    }
                    else -> throw IllegalArgumentException("Invalid escape '\\$esc' at offset ${pos - 1}")
                }
            } else {
                if (strictStrings) require(c.code >= 0x20)
                scratch.append(c)
            }
        }
        throw IllegalArgumentException("Unterminated string")
    }

    private fun readStringOrDefault(defaultValue: String): String {
        skipWs()
        if (pos >= len) return defaultValue
        return when (src[pos]) {
            '"' -> readString()
            'n' -> {
                skipValue()
                defaultValue
            }
            else -> {
                val start = pos
                skipPrimitiveToken()
                src.substring(start, pos)
            }
        }
    }

    fun readRequiredBoolean(): Boolean {
        skipWs()
        if (consumeLiteral("true")) return true
        if (consumeLiteral("false")) return false
        error("Invalid boolean")
    }

    fun readRequiredNonNegativeLong(): Long {
        skipWs()
        val start = pos
        while (pos < len && src[pos] in '0'..'9') pos++
        require(pos > start && (pos == start + 1 || src[start] != '0'))
        return requireNotNull(src.substring(start, pos).toLongOrNull())
    }

    fun readNullableNonNegativeLong(): Long? {
        skipWs()
        if (consumeLiteral("null")) return null
        return readRequiredNonNegativeLong()
    }

    fun requireEnd() {
        skipWs()
        require(pos == len)
    }

    fun readBooleanOrDefault(defaultValue: Boolean): Boolean {
        skipWs()
        if (consumeLiteral("true")) return true
        if (consumeLiteral("false")) return false
        if (pos < len && src[pos] == '"') {
            return when (readString().lowercase()) {
                "true" -> true
                "false" -> false
                else -> defaultValue
            }
        }
        skipValue()
        return defaultValue
    }

    private fun readLongOrDefault(defaultValue: Long): Long {
        skipWs()
        if (pos >= len) return defaultValue
        if (src[pos] == '"') {
            val s = readString()
            return s.toLongOrNull() ?: s.toDoubleOrNull()?.toLong() ?: defaultValue
        }
        if (consumeLiteral("null")) return defaultValue
        val start = pos
        skipPrimitiveToken()
        val raw = src.substring(start, pos)
        if (raw.isEmpty()) return defaultValue
        return raw.toLongOrNull() ?: raw.toDoubleOrNull()?.toLong() ?: defaultValue
    }

    fun skipValue() {
        skipWs()
        if (pos >= len) throw IllegalArgumentException("Unexpected end of JSON at offset $pos")
        when (src[pos]) {
            '"' -> {
                readString()
            }
            '{' -> {
                pos++
                skipWs()
                if (consumeIf('}')) return
                while (true) {
                    readString()
                    expect(':')
                    skipValue()
                    skipWs()
                    if (consumeIf('}')) return
                    expect(',')
                }
            }
            '[' -> {
                pos++
                skipWs()
                if (consumeIf(']')) return
                while (true) {
                    skipValue()
                    skipWs()
                    if (consumeIf(']')) return
                    expect(',')
                }
            }
            else -> skipPrimitiveToken()
        }
    }

    private fun skipPrimitiveToken() {
        val start = pos
        while (pos < len) {
            when (src[pos]) {
                ',', '}', ']', ' ', '\t', '\r', '\n' -> break
                else -> pos++
            }
        }
        if (pos == start) throw IllegalArgumentException("Unexpected char '${src[pos]}' at offset $pos")
    }

    private fun consumeLiteral(lit: String): Boolean {
        if (!src.startsWith(lit, pos)) return false
        val after = pos + lit.length
        if (after < len) {
            when (src[after]) {
                ',', '}', ']', ' ', '\t', '\r', '\n' -> Unit
                else -> return false
            }
        }
        pos = after
        return true
    }
}

