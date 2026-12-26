package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.assertEquals
import org.junit.Test

class MoltPartialAllocationTest {
    @Test fun unalignedSuffixAndReclaimUsePhysicalUnits() {
        for (unit in listOf(4096L,65536L)) {
            val total=3*unit+19
            val marker=32L
            // Adjacent suffixes share a block, without double-counting it.
            assertEquals(4*unit,MoltPartialAllocation.range(1,total+marker,unit))
            assertEquals(3*unit,MoltPartialAllocation.range(unit+1,total+marker,unit))
            assertEquals(2*unit,MoltPartialAllocation.range(2*unit+1,total+marker,unit))
            // A write straddling a block boundary touches two blocks.
            assertEquals(2*unit,MoltPartialAllocation.range(unit-1,unit+1,unit))
            assertEquals(0L,MoltPartialAllocation.range(unit-1,unit-1,unit))
            // Do not credit an unproved original partial EOF block.
            assertEquals(unit,MoltPartialAllocation.retired(total,unit+1,unit))
            assertEquals(0L,MoltPartialAllocation.retired(total,2*unit+1,unit))
            assertEquals(0L,MoltPartialAllocation.retired(total,total,unit))
        }
    }

    @Test fun reportedUnitUsesLargerBoundedPowerOfTwo() {
        assertEquals(65536L,MoltPartialAllocation.unit(4096,65536))
        assertEquals(65536L,MoltPartialAllocation.unit(65536,4096))
        assertEquals(4096L,MoltPartialAllocation.unit(512,1024))
        assertEquals(4096L,MoltPartialAllocation.unit(0,0))
        assertEquals(4096L,MoltPartialAllocation.unit(8193,0))
        assertEquals(4096L,MoltPartialAllocation.unit(Long.MAX_VALUE,4096))
    }
}
