package com.kerneldroid.karchiver.data.lowspace

/**
 * Cumulative conservative reclaim forecast for a mixed-device direct set.
 * Only full blocks of originally dense, unshared anchor-device files can
 * contribute. Other devices are never probed and never credited. A missing
 * or ambiguous anchor extent proof disables this optional forecast entirely:
 * writing a replacement trailer into a sparse hole could consume blocks.
 *
 * This is not a reservation or part of the physical cut proof. The existing
 * WAL, live destination-space checks and per-volume truncation fences remain
 * authoritative.
 */
internal class MoltAnchorReclaimForecast private constructor(
    private val parts: List<Part>,
    private val rawCapacity: Long?
) {
    private data class Part(val length: Long, val unit: Long?)
    private val totalLength = parts.fold(0L) { sum, part -> Math.addExact(sum, part.length) }
    private val freedSuffix = LongArray(parts.size + 1).also { suffix ->
        for (index in parts.indices.reversed()) {
            suffix[index] = Math.addExact(suffix[index + 1], freed(parts[index], 0L))
        }
    }

    /** Only full original blocks beyond the *rounded up* new EOF count. */
    private fun freed(part: Part, newLength: Long): Long {
        val unit = part.unit ?: return 0L
        if (newLength !in 0L..part.length) return 0L
        val oldWhole = part.length / unit
        val newOccupied = newLength / unit + if (newLength % unit == 0L) 0L else 1L
        return (oldWhole - newOccupied).coerceAtLeast(0L) * unit
    }

    fun raw(newSize: Long): Long {
        val capacity = rawCapacity ?: return 0L
        if (newSize < 0L || newSize > totalLength) return 0L
        val index = (newSize / capacity).toInt()
        if (index >= parts.size) return 0L
        val part = parts[index]
        val length = (newSize - capacity * index).coerceIn(0L, part.length)
        return Math.addExact(freed(part, length), freedSuffix[index + 1])
    }

    /** Classic ZIP keeps the split marker plus logical data prefix on numbered
     * volumes; the replacement directory is always in the final physical file.
     * Return null when this conservative projected trailer would not fit. */
    fun classic(boundary: Long, trailerBytes: Long): Long? {
        if (rawCapacity != null || boundary < 0L || trailerBytes !in 22L..MoltClassicZipAccess.MAX_TRAILER.toLong()) return null
        var keep = Math.addExact(boundary, 4L)
        var total = 0L
        for (part in parts.dropLast(1)) {
            val length = minOf(keep, part.length)
            keep -= length
            total = Math.addExact(total, freed(part, length))
        }
        val finalLength = Math.addExact(keep, trailerBytes)
        if (finalLength > parts.last().length) return null
        return Math.addExact(total, freed(parts.last(), finalLength))
    }

    companion object {
        private const val MAX_PROBED_PARTS = 32

        fun capture(
            sources: List<LowSpaceArchiveAccess>, destinationDevice: Long, rawCapacity: Long?,
            checkCancelled: () -> Unit
        ): MoltAnchorReclaimForecast? {
            if (sources.size < 2) return null
            val original = sources.map { it.length }
            if (original.any { it < 0L } ||
                sources.indices.count { sources[it].device == destinationDevice && original[it] > 0 } > MAX_PROBED_PARTS
            ) return null
            if (rawCapacity != null && (rawCapacity <= 0L || rawCapacity > Long.MAX_VALUE / sources.size ||
                    original.any { it > rawCapacity })) return null
            val parts = sources.mapIndexed { index, source ->
                checkCancelled()
                val size = original[index]
                if (size < 0 || source.length != size) refuseSource()
                if (source.device != destinationDevice || size == 0L) {
                    Part(size, null)
                } else {
                    if (!source.verifyNamedSource()) refuseSource()
                    val unit = source.denseAllocationUnit() ?: return null
                    if (!source.verifyNamedSource() || source.length != size) refuseSource()
                    if (unit !in 4096L..1024L * 1024L || unit and (unit - 1L) != 0L) return null
                    Part(size, unit)
                }
            }
            if (sources.map { it.length } != original) refuseSource()
            return MoltAnchorReclaimForecast(parts, rawCapacity)
        }
    }
}
