package com.kerneldroid.karchiver.data.search

import android.os.ParcelFileDescriptor
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.FormatRegistry
import com.kerneldroid.karchiver.data.SortBy
import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import com.kerneldroid.karchiver.data.elevation.canUseElevatedForPath
import com.kerneldroid.karchiver.data.elevation.isAndroidDataOrObbPath
import com.kerneldroid.karchiver.data.elevation.isAndroidSystemPath
import com.kerneldroid.karchiver.data.isOwnAppExternalDataPath
import com.kerneldroid.karchiver.data.trash.TRASH_DIR_NAME
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

data class SearchOptions(
    val searchInContent: Boolean = false,
    val searchInArchives: Boolean = true,
    val caseSensitive: Boolean = false,
    val maxScanBytes: Long = ContentScanner.DEFAULT_MAX_BYTES,
    val hideHidden: Boolean = false,
    val elevationMode: String = "off",
    val excludeElevated: Boolean = false,
    val maxResults: Int = 500,
    val maxScanned: Int = 20_000,
    val maxArchiveScanBytes: Long = (maxScanBytes.coerceIn(0L, 16L shl 20) * 4)
)

data class DeepSearchResult(
    val items: List<FileItem>, val scanned: Int, val capped: Boolean,
    val skippedEncrypted: Int = 0, val skippedLimited: Int = 0
)

fun SearchQuery.requiresDeepSearch(options: SearchOptions): Boolean =
    contentParts.isNotEmpty() || ((archiveParts.isNotEmpty() || sift.hasMembers || sift.namesOnly != null) && options.searchInArchives) ||
        (options.searchInContent && nameParts.isNotEmpty())

class DeepSearch @JvmOverloads constructor(
    private val repo: FileSystemRepository,
    private val privateTrashRoot: () -> File? = { null }
) {
    private companion object {
        // A cancelled UI session can still be unwinding a codec. Bound all concurrent
        // decoders, including searches from a second browser window.
        val archiveSlots = Semaphore(2)
    }
    private val archives = SiftArchiveScanner(repo, SiftIndexCache())
    private data class Evaluation(val item: FileItem? = null, val encrypted: Int = 0, val limited: Int = 0)
    private val EvaluationPulse = Evaluation() // unique identity, not a scanned item

    suspend fun run(root: File, query: SearchQuery, options: SearchOptions, elevated: ElevatedFS?, onProgress: (Int) -> Unit): DeepSearchResult =
        runStreaming(root, query, options, elevated, {}, { onProgress(it) })

    suspend fun runStreaming(
        root: File, query: SearchQuery, options: SearchOptions, elevated: ElevatedFS?,
        onPartial: suspend (List<FileItem>) -> Unit, onProgress: suspend (Int) -> Unit
    ): DeepSearchResult = scan(root, query, options, elevated, null, onPartial, onProgress, {})

    internal suspend fun runInteractive(
        root: File, query: SearchQuery, options: SearchOptions, elevated: ElevatedFS?,
        gate: SearchRoundGate, onUpdate: suspend (DeepSearchResult) -> Unit
    ): DeepSearchResult = scan(root, query, options, elevated, gate, {}, {}, onUpdate)

    private suspend fun scan(
        root: File, query: SearchQuery, options: SearchOptions, elevated: ElevatedFS?,
        gate: SearchRoundGate?, onPartial: suspend (List<FileItem>) -> Unit,
        onProgress: suspend (Int) -> Unit, onUpdate: suspend (DeepSearchResult) -> Unit
    ): DeepSearchResult = withContext(Dispatchers.IO) {
        coroutineScope {
            val work = Channel<FileItem>(2)
            val done = Channel<Evaluation>(2)
            val producer = launch {
                try {
                    var admitted = 0
                    val stack = ArrayDeque<File>()
                    val seen = HashSet<String>()
                    val activeElevated = if (options.excludeElevated) null else elevated
                    val privateTrash = privateTrashRoot()?.canonicalFile?.toPath()
                    fun excludedElevatedPath(path: String) = options.excludeElevated && (
                        (isAndroidDataOrObbPath(path) && !isOwnAppExternalDataPath(path)) ||
                            isAndroidSystemPath(path)
                        )
                    fun excludedName(name: String) = name == TRASH_DIR_NAME || (options.hideHidden && name.startsWith('.'))
                    fun excludedPath(path: Path) = (privateTrash != null && path.startsWith(privateTrash)) ||
                        path.any { excludedName(it.toString()) } ||
                        excludedElevatedPath(path.toString())

                    if (!excludedPath(root.toPath().toAbsolutePath().normalize())) stack.addLast(root)
                    while (stack.isNotEmpty() && admitted < options.maxScanned) {
                        ensureActive()
                        gate?.checkpoint()
                        val dir = stack.removeLast()
                        val canonical = try { dir.canonicalFile } catch (_: java.io.IOException) { continue }
                        val path = canonical.path
                        val dirPath = canonical.toPath()
                        if (excludedPath(dirPath) || !seen.add(path)) continue
                        val useElevated = activeElevated != null && (isAndroidDataOrObbPath(path) || isAndroidSystemPath(path)) &&
                            canUseElevatedForPath(path, write = false)
                        val entries = try {
                            repo.listDir(dir, SortBy.NAME, true, true, elevated = activeElevated, elevatedFirst = useElevated)
                        } catch (e: CancellationException) { throw e } catch (_: Exception) { continue }
                        for (entry in entries) {
                            ensureActive()
                            gate?.checkpoint()
                            if (excludedName(entry.name)) continue
                            val entryPath = dirPath.resolve(entry.name)
                            if (privateTrash != null && entryPath == privateTrash) continue
                            if (excludedElevatedPath(entry.file.absolutePath) || excludedElevatedPath(entryPath.toString())) continue
                            // A visible alias must not expose a hidden, trashed, or excluded elevated target.
                            if (Files.isSymbolicLink(entry.file.toPath())) {
                                val target = try { entry.file.canonicalFile } catch (_: java.io.IOException) { continue }
                                if (excludedPath(target.toPath())) continue
                            }
                            if (entry.isDirectory) stack.addLast(entry.file)
                            work.send(entry)
                            if (++admitted >= options.maxScanned) break
                        }
                    }
                } finally { work.close() }
            }
            val activeElevated = if (options.excludeElevated) null else elevated
            val scanner = ContentScanner(options.maxScanBytes, query.sift.caseSensitive ?: options.caseSensitive)
            val workers = List(2) {
                launch {
                    for (item in work) {
                        ensureActive()
                        gate?.checkpoint()
                        done.send(evaluate(item, root, query, options, scanner, activeElevated))
                    }
                }
            }
            launch { workers.joinAll(); done.close() }
            val results = ArrayList<FileItem>()
            var scanned = 0
            var encrypted = 0
            var limited = 0
            var capped = false
            var lastEmit = Long.MIN_VALUE
            var emitted = 0
            // A phase change wakes the collector even with no completed file in the
            // channel, so a pause always flushes the latest partial results and counts.
            val phasePulse = Channel<Unit>(Channel.CONFLATED)
            val phaseObserver = gate?.let { control ->
                launch { control.phase.collect { phasePulse.trySend(Unit) } }
            }
            fun snapshot() = DeepSearchResult(
                results.sortedWith(compareBy<FileItem> { it.name.lowercase() }.thenBy { it.name }),
                scanned, capped, encrypted, limited
            )
            try {
                while (true) {
                    val evaluation = if (gate == null) done.receiveCatching().getOrNull() else {
                        select<Evaluation?> {
                            done.onReceiveCatching { it.getOrNull() }
                            phasePulse.onReceive {
                                onUpdate(snapshot())
                                emitted = results.size
                                lastEmit = System.nanoTime()
                                EvaluationPulse
                            }
                        }
                    }
                    if (evaluation == null) break
                    if (evaluation === EvaluationPulse) continue
                    scanned++
                    encrypted = (encrypted.toLong() + evaluation.encrypted).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    limited = (limited.toLong() + evaluation.limited).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    evaluation.item?.let(results::add)
                    capped = results.size >= options.maxResults || scanned >= options.maxScanned
                    val now = System.nanoTime()
                    if (gate != null) {
                        if (scanned == 1 || (results.isNotEmpty() && emitted == 0) || now - lastEmit >= 100_000_000L ||
                            gate.phase.value == DeepSearchPhase.PAUSED || capped) {
                            onUpdate(snapshot())
                            emitted = results.size
                            lastEmit = now
                        }
                    } else {
                        if (results.size != emitted && (emitted == 0 || now - lastEmit >= 100_000_000L)) {
                            onPartial(results.toList())
                            lastEmit = now
                            emitted = results.size
                        }
                        if (scanned % 25 == 0) onProgress(scanned)
                    }
                    if (capped) break
                }
            } finally {
                phaseObserver?.cancel()
                phasePulse.cancel()
                producer.cancel()
                workers.forEach { it.cancel() }
            }
            onProgress(scanned)
            snapshot()
        }
    }

    private suspend fun evaluate(item: FileItem, root: File, query: SearchQuery, options: SearchOptions,
                                 scanner: ContentScanner, elevated: ElevatedFS?): Evaluation {
        if (!query.matchesBase(item.extension, item.isDirectory, item.size, item.lastModified)) return Evaluation()
        val nameMatched = query.nameParts.all { item.name.contains(it, ignoreCase = query.sift.caseSensitive != true) }
        val memberQuery = query.archiveParts.isNotEmpty() || query.sift.hasMembers || query.sift.namesOnly != null
        // In an explicit member mode only unqualified terms may fall back to member contents;
        // name: remains an outer filename restriction. Preserve the original fallback otherwise.
        val maySearchOuterTerms = options.searchInContent && query.sift.namesOnly == null
        if (!nameMatched && !maySearchOuterTerms) return Evaluation()
        val needles = (query.contentParts + if (!nameMatched) query.nameParts else emptyList()).distinct()
        if (item.isDirectory) {
            if (memberQuery || needles.isNotEmpty() || !nameMatched) return Evaluation()
            return Evaluation(result(item, root, null))
        }
        val archive = FormatRegistry.isArchiveFile(item.name)
        if (memberQuery && (!archive || !options.searchInArchives)) return Evaluation()
        if (archive && (memberQuery || needles.isNotEmpty())) {
            if (!options.searchInArchives) return Evaluation()
            val match = archiveSlots.withPermit { archives.scan(item.file, query, needles, options, elevated) }
            return Evaluation(match.snippet?.let { result(item, root, it) }, match.encrypted, match.limited)
        }
        if (needles.isEmpty()) return Evaluation(result(item, root, null))
        val hit = readText(item, needles, scanner, elevated) ?: return Evaluation()
        return Evaluation(result(item, root, hit.snippet))
    }

    private suspend fun readText(item: FileItem, needles: List<String>, scanner: ContentScanner, elevated: ElevatedFS?): ContentMatch? {
        val ctx = currentCoroutineContext()
        val ins = try { item.file.inputStream() } catch (_: Exception) { null }
        return try {
            if (ins != null) return ins.use { scanner.scanChecked(it, needles) { ctx.ensureActive() } }
            val fd = (if (repo.safAutoFallback) repo.safBridge?.openReadFdFor(item.file, repo.safVolumes) else null)
                ?: elevated?.takeIf { canUseElevatedForPath(item.file.absolutePath, write = false) }?.openReadFd(item.file.absolutePath)
                ?: return null
            ParcelFileDescriptor.AutoCloseInputStream(fd).use { scanner.scanChecked(it, needles) { ctx.ensureActive() } }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    }

    private fun result(item: FileItem, root: File, snippet: String?): FileItem =
        item.copy(name = item.file.relativeToOrNull(root)?.path?.ifEmpty { item.name } ?: item.name, snippet = snippet)
}
