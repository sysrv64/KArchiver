// SPDX-License-Identifier: GPL-3.0-only
package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.space.SPACE_FIXED_COST
import com.kerneldroid.karchiver.data.space.SPACE_RESERVE
import com.kerneldroid.karchiver.data.space.portableOutputLeaf
import com.kerneldroid.karchiver.data.space.portablePathKey

/**
 * An ordinary extraction creates a complete tree. Unlike a Molt plan this value has
 * no mutation strategy, reclaim credits or permission to run. Counts include implicit
 * directories but exclude the selected destination root (charged in the estimate).
 * No entry names or credentials escape the scan.
 */
internal class NormalArchiveContents private constructor(
    val packedBytes: Long,
    val totalBytes: Long,
    private val sizes: LongArray,
    val dirCount: Int,
    private val singleSource: Boolean,
    val cacheScratchUnknown: Boolean,
    private val topLevelKeys: IntArray?
) {
    val fileCount: Int get() = sizes.size

    /** A hash collision only refuses a quote. Neither names nor access credentials are retained. */
    fun excludesExistingTopLevel(name: String): Boolean {
        val keys = topLevelKeys ?: return false
        return portableOutputLeaf(name) && keys.binarySearch(portablePathKey(name).hashCode()) < 0
    }

    /**
     * Additional bytes on **one** filesystem, including the 64 MiB free-space
     * reserve and 1 MiB fixed overhead. A staged full output may coexist with the
     * final tree; a fallback input copy may coexist with both. No credit for an
     * existing source, overwritten output or a different device's free space.
     */
    fun requiredBytes(blockSize: Long, treeCopies: Int = 1, sourceCopy: Boolean = false): Long? {
        if (cacheScratchUnknown || blockSize <= 0 || treeCopies !in 0..2 || (treeCopies == 0 && !sourceCopy) ||
            (sourceCopy && !singleSource)) return null
        fun rounded(n: Long): Long {
            val r = n % blockSize
            return if (r == 0L) n else Math.addExact(n, blockSize - r)
        }
        return try {
            var required = Math.addExact(SPACE_RESERVE, rounded(SPACE_FIXED_COST))
            if (treeCopies != 0) {
                // Charge one allocation for each pathname, including the root,
                // in addition to the allocation-rounded payload of every file.
                var tree = Math.multiplyExact(1L + sizes.size + dirCount, blockSize)
                for (size in sizes) tree = Math.addExact(tree, rounded(size))
                required = Math.addExact(required, Math.multiplyExact(tree, treeCopies.toLong()))
            }
            if (sourceCopy) {
                val input = Math.addExact(rounded(packedBytes), Math.multiplyExact(2L, blockSize))
                required = Math.addExact(required, input) // input file and private staging directory
            }
            required
        } catch (_: ArithmeticException) {
            null
        }
    }

    internal companion object {
        fun <T> from(
            entries: List<T>, packed: Long, singleSource: Boolean, scratchUnknown: Boolean, check: () -> Unit,
            pathOf: (T) -> String, dirOf: (T) -> Boolean, sizeOf: (T) -> Long
        ): NormalArchiveContents {
            // The ordinary native extractor's default limits (not the relaxed or Molt limits).
            require(packed >= 0 && entries.size <= 200_000)
            val dirs = HashSet<String>()
            var pathUnits = 0L
            var total = 0L
            var count = 0
            val sizes = LongArray(entries.size)
            var keys: IntArray? = IntArray(entries.size)
            var nkeys = 0
            for (entry in entries) {
                check()
                val path = pathOf(entry)
                if (path.isNotEmpty() && keys != null) {
                    val top = path.substringBefore('/')
                    if (!portableOutputLeaf(top)) keys = null
                    else keys[nkeys++] = portablePathKey(top).hashCode()
                }
                var end = if (dirOf(entry)) path.length else path.lastIndexOf('/')
                while (end > 0) {
                    if (!dirs.add(path.substring(0, end))) break // ancestors already charged
                    pathUnits += end
                    require(dirs.size <= 250_000 && pathUnits <= 8L * 1024 * 1024)
                    end = path.lastIndexOf('/', end - 1)
                }
                if (!dirOf(entry)) {
                    val size = sizeOf(entry)
                    require(size in 0..8L * 1024 * 1024 * 1024)
                    total = Math.addExact(total, size)
                    require(total <= 64L * 1024 * 1024 * 1024)
                    sizes[count++] = size
                }
            }
            return NormalArchiveContents(packed, total, if (count == sizes.size) sizes else sizes.copyOf(count),
                dirs.size, singleSource, scratchUnknown,
                keys?.let { (if (nkeys == it.size) it else it.copyOf(nkeys)).apply { sort() } })
        }
    }
}
