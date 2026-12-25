package com.kerneldroid.karchiver.data.search

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes

/** Only direct, readable regular files qualify. Never share SAF or elevated metadata across grants. */
internal data class SiftStamp(val path: String, val mtime: Long, val size: Long) {
    companion object {
        fun read(file: File): SiftStamp? = try {
            val path = file.toPath()
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (!attrs.isRegularFile || !Files.isReadable(path)) null
            else SiftStamp(path.toRealPath().toString(), attrs.lastModifiedTime().toMillis(), attrs.size())
        } catch (_: java.io.IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }
}

internal data class SiftMember(val name: String, val size: Long?, val mtimeMs: Long?, val isDirectory: Boolean = false)
internal data class SiftIndex(val format: String, val entries: List<SiftMember>, val encrypted: Int = 0)

/** Metadata only: a scan interrupted by cancellation, malformed input or a budget is never cached. */
internal class SiftIndexCache(private val maxArchives: Int = 24, private val maxWeight: Int = 2 * 1024 * 1024) {
    private data class Slot(val stamp: SiftStamp, val hideHidden: Boolean, val index: SiftIndex, val weight: Long)

    private val slots = LinkedHashMap<String, Slot>(16, .75f, true)
    private var weight = 0L

    @Synchronized
    fun get(stamp: SiftStamp, hideHidden: Boolean = false): SiftIndex? {
        val slot = slots[stamp.path] ?: return null
        if (slot.stamp == stamp && slot.hideHidden == hideHidden) return slot.index
        weight -= slot.weight
        slots.remove(stamp.path)
        return null
    }

    @Synchronized
    fun put(stamp: SiftStamp, index: SiftIndex, hideHidden: Boolean = false) {
        slots.remove(stamp.path)?.let { weight -= it.weight }
        val cost = 128L + 2L * stamp.path.length + index.entries.sumOf { 112L + 2L * it.name.length }
        if (cost > maxWeight || maxArchives < 1) return
        val iter = slots.entries.iterator()
        while ((weight + cost > maxWeight || slots.size >= maxArchives) && iter.hasNext()) {
            weight -= iter.next().value.weight
            iter.remove()
        }
        slots[stamp.path] = Slot(stamp, hideHidden, index, cost)
        weight += cost
    }
}

/** These selectors apply to the same archive member. Unprefixed size/ext/date still select outer files. */
data class SiftFilters(
    val memberNames: List<String> = emptyList(),
    val memberGlobs: List<String> = emptyList(),
    val memberRegex: String? = null,
    val memberExtensions: Set<String> = emptySet(),
    val minSize: Long? = null,
    val maxSize: Long? = null,
    val afterMs: Long? = null,
    val beforeMs: Long? = null,
    val caseSensitive: Boolean? = null,
    val namesOnly: Boolean? = null,
    val modeTerms: List<String> = emptyList()
) {
    val hasMembers: Boolean get() = memberNames.isNotEmpty() || memberGlobs.isNotEmpty() || memberRegex != null ||
        memberExtensions.isNotEmpty() || minSize != null || maxSize != null || afterMs != null || beforeMs != null

    internal fun memberPredicate(sensitive: Boolean): (SiftMember) -> Boolean {
        val regex = memberRegex?.let { SiftPattern.regex(it, sensitive) }
        if (memberRegex != null && regex == null) return { false }
        val globs = memberGlobs.map { SiftPattern.glob(if (sensitive) it else it.lowercase(), true) ?: return { false } }
        return { member ->
            val path = if (sensitive) member.name else member.name.lowercase()
            val leaf = path.trimEnd('/').substringAfterLast('/')
            memberNames.all { path.contains(if (sensitive) it else it.lowercase()) } &&
                globs.indices.all { globs[it].matches(if ('/' in memberGlobs[it]) path else leaf) } &&
                (regex == null || regex.matches(member.name)) &&
                (memberExtensions.isEmpty() || (!member.isDirectory && leaf.substringAfterLast('.', "").lowercase() in memberExtensions)) &&
                (minSize == null || (!member.isDirectory && member.size != null && member.size >= minSize)) &&
                (maxSize == null || (!member.isDirectory && member.size != null && member.size <= maxSize)) &&
                (afterMs == null || (member.mtimeMs != null && member.mtimeMs >= afterMs)) &&
                (beforeMs == null || (member.mtimeMs != null && member.mtimeMs <= beforeMs))
        }
    }
}
