package com.kerneldroid.karchiver.presentation.browser

/** Cache is only a bounded, short-lived historical observation. It never supplies exact bytes
 * to selection or a new measurement, and never stores a privileged or partially visible total. */
internal class FolderObservationCache<K>(
    private val maxFolders: Int = 16,
    private val maxAgeMs: Long = 120_000L
) {
    internal data class Previous(val bytes: Long, val directoryHints: Set<String>)
    private data class Cached(val rootIdentity: Any, val timestamp: Long, val previous: Previous)
    private val cache = LinkedHashMap<K, Cached>(16, 0.75f, true)

    @Synchronized fun previous(key: K, identity: Any?, now: Long): Previous? {
        val entry = cache[key] ?: return null
        if (identity == null || identity != entry.rootIdentity || now < entry.timestamp ||
            now - entry.timestamp > maxAgeMs
        ) {
            cache.remove(key)
            return null
        }
        return entry.previous
    }

    @Synchronized fun store(key: K, identity: Any?, observedAt: Long, observation: FolderScanObservation) {
        val exact = observation.measured.exactBytes
        if (identity == null || observation.usedNonlocal || exact == null) {
            cache.remove(key)
            return
        }
        cache[key] = Cached(identity, observedAt, Previous(exact,
            observation.directoryHints.asSequence().take(FOLDER_SCAN_MEMORY_DIRS).toSet()))
        while (cache.size > maxFolders.coerceAtLeast(1)) cache.entries.iterator().run { next().let { remove() } }
    }

    @Synchronized fun clear() { cache.clear() }
}

/** A previous measurement is a display hint, not a cache hit for a new gesture. */
internal fun shouldRequestFolderMeasurement(
    sameRequest: Boolean,
    running: Boolean,
    completed: Boolean,
    newGesture: Boolean
): Boolean = !sameRequest || !running && (newGesture || !completed)

/** PullToRefresh's distance can remain positive throughout the release animation. */
internal fun shouldShowPullMeasurement(
    fingerPulling: Boolean, distanceFraction: Float, refreshing: Boolean, blocked: Boolean
): Boolean = fingerPulling && distanceFraction > 0.08f && !refreshing && !blocked


/** A pane can return to the exact same path before its old worker finishes. Path alone is
 * not ownership; both the request identity and invalidation epoch must still agree. */
internal fun ownsFolderMeasurement(
    request: Long, currentRequest: Long, epoch: Long, currentEpoch: Long,
    path: String, currentPath: String
): Boolean = request == currentRequest && epoch == currentEpoch && path == currentPath
