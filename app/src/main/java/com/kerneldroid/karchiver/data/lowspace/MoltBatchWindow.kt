package com.kerneldroid.karchiver.data.lowspace

/** A fresh window for each cut. The journal reserve is never staging space. */
internal class MoltBatchWindow(free: Long, reserve: Long) {
    val available = (free.coerceAtLeast(0L) - reserve).coerceAtLeast(0L)
    private var staged = 0L
    private var largest = 0L
    private var count = 0

    // Spend more of a small window to amortize trailer writes. Bound pause latency
    // on roomy volumes and leave room for one copy if rename and link both fail.
    private val budget = (available / 4).coerceIn(128L * 1024, MAX_BYTES)

    fun include(bytes: Long, files: Int = 1, largestFile: Long = bytes): Boolean {
        require(bytes >= 0)
        require(files in 1..MAX_FILES)
        if (count + files > MAX_FILES) return false
        val copy = maxOf(largest, largestFile)
        // Always inspect the first entry: a verified existing file costs nothing,
        // and a single large output may fit with atomic publication.
        if (count > 0 && (bytes > budget - staged || bytes > available - staged - copy)) return false
        staged += bytes
        largest = copy
        count += files
        return true
    }

    companion object {
        const val MAX_FILES = 64
        const val MAX_BYTES = 32L * 1024 * 1024
    }
}
