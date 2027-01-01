package com.kerneldroid.karchiver.data.search

import android.os.ParcelFileDescriptor
import androidx.annotation.Keep
import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.data.isolatedArchiveInspectionEnabled
import com.kerneldroid.karchiver.data.withIsolatedSiftSource
import com.kerneldroid.karchiver.data.isolation.ArchiveInspectionStatus
import com.kerneldroid.karchiver.data.isolation.IsolatedInspectionException
import com.kerneldroid.karchiver.data.isolation.IsolatedZipInspector
import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import com.kerneldroid.karchiver.data.elevation.canUseElevatedForPath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

@Keep
internal object SiftBridge {
    @JvmStatic external fun siftStart(): Long
    @JvmStatic external fun siftCancel(token: Long)
    @JvmStatic external fun siftFinish(token: Long)
    @JvmStatic external fun siftScanIsolated(fd: Int, nameHint: String, request: String, out: java.nio.ByteBuffer): Int
    @JvmStatic external fun siftScan(path: String, fd: Int, request: String, token: Long): String
}

internal data class SiftOutcome(val snippet: String? = null, val encrypted: Int = 0, val limited: Int = 0)
internal data class SiftHit(val term: Int, val name: String, val line: Int, val snippet: String)
internal data class SiftResponse(val index: SiftIndex, val hits: List<SiftHit>, val truncated: Boolean,
                                val limited: Int, val unsupported: Boolean)

internal fun interface SiftSource {
    suspend fun scan(file: File, readable: Boolean, elevated: ElevatedFS?, request: String): String?
    val strictReply: Boolean get() = false
    suspend fun <T> withScan(
        file: File, options: SearchOptions, elevated: ElevatedFS?, block: suspend (SiftSource) -> T
    ): T = block(this)
}

internal class SiftArchiveScanner(private val source: SiftSource, private val cache: SiftIndexCache) {
    constructor(repo: FileSystemRepository, cache: SiftIndexCache) : this(SiftNativeSource(repo), cache)

    suspend fun scan(
        file: File, query: SearchQuery, needles: List<String>, options: SearchOptions, elevated: ElevatedFS?
    ): SiftOutcome = try {
        source.withScan(file, options, elevated) { scoped ->
            scanScoped(scoped, file, query, needles, options, elevated)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: IsolatedInspectionException) {
        // An unavailable/bounded worker is not a confirmed negative search.
        // The existing UI surfaces this through skippedLimited.
        SiftOutcome(limited = 1)
    }

    private suspend fun scanScoped(
        scoped: SiftSource, file: File, query: SearchQuery, needles: List<String>,
        options: SearchOptions, elevated: ElevatedFS?
    ): SiftOutcome {
        val ctx = currentCoroutineContext()
        val f = query.sift
        val sensitive = f.caseSensitive ?: options.caseSensitive
        val namesSensitive = f.caseSensitive == true // Legacy archive: was always case-insensitive.
        if (f.namesOnly == true && needles.isNotEmpty()) return SiftOutcome()
        if (listOf(needles, query.archiveParts, f.modeTerms, f.memberNames, f.memberGlobs,
                f.memberExtensions.toList()).any { parts -> parts.size > 16 || parts.any { it.isEmpty() || it.length > 256 || it.toByteArray(Charsets.UTF_8).size > 256 } }) {
            return SiftOutcome(limited = 1)
        }
        val readable = try { file.isFile && file.canRead() } catch (_: SecurityException) { false }
        val stamp = if (readable) SiftStamp.read(file) else null
        var index = if (scoped.strictReply) null else stamp?.let { cache.get(it, options.hideHidden) }
        // Content-only queries already receive the validated member in their hit. Avoid
        // serializing thousands of unrelated entries to Kotlin just to warm a metadata cache.
        val useMetadata = query.archiveParts.isNotEmpty() || f.modeTerms.isNotEmpty() || f.memberRegex != null || needles.isEmpty()
        if (f.memberGlobs.any { SiftPattern.glob(if (sensitive) it else it.lowercase(), true) == null } ||
            (f.memberRegex != null && SiftPattern.regex(f.memberRegex, sensitive) == null)) return SiftOutcome(limited = 1)
        val predicate = f.memberPredicate(sensitive)
        fun eligible(idx: SiftIndex): List<SiftMember> = if (!f.hasMembers) idx.entries else
            idx.entries.filter { ctx.ensureActive(); predicate(it) }
        fun legacyHit(members: List<SiftMember>): Boolean =
            query.archiveParts.all { term -> members.any { ctx.ensureActive(); it.name.contains(term, ignoreCase = !namesSensitive) } }
        var response: SiftResponse? = null
        var observedLimited = 0
        var observedEncrypted = 0
        fun record(page: SiftResponse) {
            response = page
            observedLimited = maxOf(observedLimited, page.limited)
            observedEncrypted = maxOf(observedEncrypted, page.index.encrypted)
        }
        fun noMatch(): SiftOutcome = SiftOutcome(
            encrypted = maxOf(observedEncrypted, index?.encrypted ?: 0),
            limited = observedLimited
        )

        // Regex and name-or-content first resolve names. No regex backend ever sees payload bytes.
        if (index == null && (f.memberRegex != null || f.modeTerms.isNotEmpty())) {
            val page = read(scoped, file, readable, elevated, request(f, emptyList(), sensitive, options, true, null)) ?: return SiftOutcome()
            record(page)
            index = page.index
            if (!scoped.strictReply) save(stamp, file, page, options.hideHidden)
        }
        var members = index?.let(::eligible)
        if (members != null && (!legacyHit(members) || (f.hasMembers && members.isEmpty()))) return noMatch()
        val remaining = f.modeTerms.filterNot { term ->
            members.orEmpty().any { ctx.ensureActive(); it.name.contains(term, ignoreCase = !sensitive) }
        }
        if (f.namesOnly == true && remaining.isNotEmpty()) return noMatch()
        val content = (needles + remaining).distinct()
        if (content.size > 16) return SiftOutcome(limited = 1)
        if (index == null || content.isNotEmpty()) {
            // Only regex needs enumerated names. All other selectors run on each native header.
            val candidates = if (f.memberRegex != null && content.isNotEmpty()) {
                members.orEmpty().map { it.name }.distinct().also {
                    if (it.isEmpty()) return noMatch()
                    if (it.size > 1024 || it.sumOf { name -> name.length.toLong() } > 32_768L) return SiftOutcome(limited = 1)
                }
            } else null
            val includeIndex = index == null && useMetadata
            val page = read(scoped, file, readable, elevated, request(f, content, sensitive, options, includeIndex, candidates))
                ?: return SiftOutcome()
            record(page)
            if (includeIndex) {
                index = page.index
                if (!scoped.strictReply) save(stamp, file, page, options.hideHidden)
                members = eligible(page.index)
            }
            if (!content.indices.all { term -> page.hits.any { it.term == term } }) return noMatch()
        }
        if (useMetadata && (members == null || !legacyHit(members) || (f.hasMembers && members.isEmpty()))) return noMatch()
        val hit = response?.hits?.minByOrNull { it.term }
        val member = hit?.name ?: members?.firstOrNull { member ->
            ctx.ensureActive()
            (query.archiveParts.firstOrNull()?.let { member.name.contains(it, ignoreCase = !namesSensitive) } ?: true) &&
                (f.modeTerms.firstOrNull()?.let { member.name.contains(it, ignoreCase = !sensitive) } ?: true)
        }?.name ?: members?.firstOrNull()?.name ?: return noMatch()
        val format = response?.index?.format ?: index?.format.orEmpty()
        val snippet = buildString {
            append(safeText(format, 24)); append(" · "); append(safeText(member, 192))
            if (hit != null) {
                if (hit.line > 0) { append(':'); append(hit.line) }
                if (hit.snippet.isNotBlank()) { append(" · "); append(safeText(hit.snippet, 180)) }
            }
        }
        // Never combine a changed archive with a previously selected member name.
        if (stamp != null && stamp != SiftStamp.read(file)) {
            return SiftOutcome(limited = if (scoped.strictReply) 1 else 0)
        }
        return noMatch().copy(snippet = snippet)
    }

    private fun save(stamp: SiftStamp?, file: File, response: SiftResponse, hideHidden: Boolean) {
        if (stamp != null && !response.truncated && !response.unsupported && SiftStamp.read(file) == stamp)
            cache.put(stamp, response.index, hideHidden)
    }

    private fun request(f: SiftFilters, terms: List<String>, sensitive: Boolean, o: SearchOptions, index: Boolean,
                        candidates: List<String>?): String = JSONObject().apply {
        put("needles", JSONArray(terms)); put("caseSensitive", sensitive); put("includeIndex", index)
        put("hideHidden", o.hideHidden)
        put("memberBytes", o.maxScanBytes.coerceIn(0L, 32L shl 20)); put("totalBytes", o.maxArchiveScanBytes.coerceIn(0L, 64L shl 20))
        put("names", JSONArray(f.memberNames)); put("globs", JSONArray(f.memberGlobs)); put("extensions", JSONArray(f.memberExtensions))
        f.minSize?.let { put("minSize", it) }; f.maxSize?.let { put("maxSize", it) }
        f.afterMs?.let { put("afterMs", it) }; f.beforeMs?.let { put("beforeMs", it) }
        candidates?.let { put("candidates", JSONArray(it)) }
    }.toString()

    private suspend fun read(scoped: SiftSource, file: File, readable: Boolean, elevated: ElevatedFS?, request: String): SiftResponse? {
        return try {
            val json = scoped.scan(file, readable, elevated, request) ?: return null
            val ctx = currentCoroutineContext()
            ctx.ensureActive()
            if (scoped.strictReply) {
                val requestObject = JSONObject(request)
                return parseIsolatedSiftReport(
                    json,
                    requestObject.getJSONArray("needles").length(),
                    requestObject.getBoolean("includeIndex"),
                    requestObject.getLong("totalBytes"),
                    requestObject.getBoolean("hideHidden"),
                    ctx::ensureActive
                )
            }
            val d = JSONObject(json)
            if (d.has("error")) return null
            val encoded = d.getJSONArray("entries")
            val entries = List(encoded.length()) { i ->
                ctx.ensureActive()
                val m = encoded.getJSONObject(i)
                SiftMember(m.getString("name"), m.nullableLong("size"), m.nullableLong("mtimeMs"), m.optBoolean("isDirectory"))
            }
            val hits = d.getJSONArray("matches")
            SiftResponse(SiftIndex(d.getString("format"), entries, d.optInt("skippedEncrypted")),
                List(hits.length()) { i -> hits.getJSONObject(i).let {
                    SiftHit(it.getInt("term"), it.getString("name"), it.optInt("line"), it.optString("snippet"))
                } }, d.optBoolean("truncated"), d.optInt("skippedLimit"), d.optBoolean("unsupported"))
        } catch (e: CancellationException) { throw e }
        catch (e: IsolatedInspectionException) { throw e }
        catch (_: Exception) {
            if (scoped.strictReply) throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
            null
        }
        catch (_: UnsatisfiedLinkError) {
            if (scoped.strictReply) throw IsolatedInspectionException(ArchiveInspectionStatus.UNAVAILABLE)
            null
        }
    }

    private fun JSONObject.nullableLong(key: String): Long? = if (isNull(key)) null else getLong(key)
    private fun safeText(value: String, limit: Int): String = value.take(limit).map {
        if (it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt()) ' ' else it
    }.joinToString("")
}

private class SiftNativeSource(private val repo: FileSystemRepository) : SiftSource {
    private companion object {
        // Leave room in the common one-active/one-waiter inspection queue
        // for a foreground Preview/Verify request. Waiting searches own no FD.
        val isolatedSearchSlot = Semaphore(1)
    }
    override suspend fun <T> withScan(
        file: File, options: SearchOptions, elevated: ElevatedFS?, block: suspend (SiftSource) -> T
    ): T {
        if (!isolatedArchiveInspectionEnabled()) return block(this)
        try {
            return isolatedSearchSlot.withPermit {
                repo.withIsolatedSiftSource(file, elevated, options.elevationMode) { descriptor ->
                    val scoped = object : SiftSource {
                        override val strictReply = true
                        override suspend fun scan(
                            file: File, readable: Boolean, elevated: ElevatedFS?, request: String
                        ): String = IsolatedZipInspector.siftDescriptor(descriptor.first(), file.name, request, descriptor.drop(1))
                    }
                    block(scoped)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IsolatedInspectionException) {
            throw e
        } catch (_: Exception) {
            throw IsolatedInspectionException(ArchiveInspectionStatus.UNAVAILABLE)
        }
    }

    override suspend fun scan(file: File, readable: Boolean, elevated: ElevatedFS?, request: String): String? {
        // The isolated build must never fall back to this path.
        if (isolatedArchiveInspectionEnabled()) throw IsolatedInspectionException(ArchiveInspectionStatus.UNAVAILABLE)
        if (!RustBridge.isLoaded()) return null
        if (readable) return native(file.absolutePath, -1, request)
        val fd: ParcelFileDescriptor = (if (repo.safAutoFallback) repo.safBridge?.openReadFdFor(file, repo.safVolumes) else null)
            ?: elevated?.takeIf { canUseElevatedForPath(file.absolutePath, write = false) }?.openReadFd(file.absolutePath)
            ?: return null
        return fd.use { native(file.name, it.fd, request) }
    }

    // Cancellation trips this token on another thread while the I/O worker is inside JNI.
    // The worker releases token and descriptor only after the native scan has returned.
    private suspend fun native(path: String, fd: Int, request: String): String =
        suspendCancellableCoroutine { continuation ->
            val token = SiftBridge.siftStart()
            if (token == 0L) {
                continuation.resumeWith(Result.failure(IllegalStateException("Sift unavailable")))
            } else try {
                continuation.invokeOnCancellation { SiftBridge.siftCancel(token) }
                if (continuation.isActive) continuation.resumeWith(runCatching { SiftBridge.siftScan(path, fd, request, token) })
            } finally {
                SiftBridge.siftFinish(token)
            }
        }
}
