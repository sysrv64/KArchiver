package com.kerneldroid.karchiver.data.lowspace

/** Bounded partial-stream allocation estimates. All ranges are half-open. */
internal object MoltPartialAllocation {
    const val DEFAULT_UNIT = 4096L

    fun unit(fundamental:Long,transfer:Long):Long =
        maxOf(DEFAULT_UNIT,fundamental,transfer).takeIf { it <= 1024L*1024 && it and (it-1L)==0L }
            ?: DEFAULT_UNIT

    private fun up(bytes:Long,unit:Long):Long =
        ((bytes+unit-1L)/unit)*unit

    /** Charge every block touched by writes, even on an unaligned start. */
    fun range(start:Long,end:Long,unit:Long):Long =
        if (start==end) 0L else up(end,unit) - start/unit*unit

    /** Only complete original blocks past the rounded retained EOF. */
    fun retired(packed:Long,retained:Long,unit:Long):Long =
        (packed/unit*unit - up(retained,unit)).coerceAtLeast(0L)
}
