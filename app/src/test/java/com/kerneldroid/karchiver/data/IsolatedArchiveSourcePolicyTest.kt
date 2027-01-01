package com.kerneldroid.karchiver.data

import org.junit.Assert.*
import org.junit.Test

class IsolatedArchiveSourcePolicyTest {
    @Test fun volumeSetsHaveUnambiguousNumericOrderFromAnyPart() {
        for (set in listOf(
            listOf("A.z01", "a.Z02", "a.zip"), listOf("A.rar", "a.R00", "a.r01"),
            listOf("A.part01.RAR", "A.part02.rar"), listOf("a.7z.001", "a.7z.002"),
            listOf("a.zip.001", "a.zip.002"), listOf("a.001", "a.002")
        )) {
            for (selected in set) {
                assertEquals(set, IsolatedVolumes.resolve(selected,
                    (set.reversed() + listOf("nope", "a.zip.2026")).asSequence()))
            }
        }
    }

    @Test fun paddingRollsOverAtOneHundredFromEitherEnd() {
        val set = (1..192).map { "example.zip." + it.toString().padStart(2, '0') }
        for (selected in listOf(set.first(), set.last())) {
            assertEquals(set, IsolatedVolumes.resolve(selected, set.reversed().asSequence()))
        }
    }

    @Test fun gappedAmbiguousMissingAndOversizedSetsFailClosed() {
        for (set in listOf(
            listOf("a.zip.01", "a.zip.002"), listOf("a.zip.01", "a.zip.001", "a.zip.02"),
            listOf("a.z01", "a.z02"), listOf("a.rar", "a.r01"),
            listOf("a.7z.001", "a.7z.003"), listOf("a.zip.001", "A.ZIP.001", "a.zip.002"),
            listOf("a.part1.rar", "a.part01.rar"), listOf("a.7z.002"),
            (1..193).map { "a.7z.$it" }
        )) {
            assertThrows(SecurityException::class.java) {
                IsolatedVolumes.resolve(set.first(), set.asSequence())
            }
        }
    }

    @Test fun explicitVolumesNeverEnterSingleDescriptorRoute() {
        for (name in listOf("data.zip.001", "data.7z.002", "data.z01", "data.r00", "data.part01.RAR", "data.001")) {
            assertTrue(name, IsolatedArchiveSourcePolicy.explicitSplit(name))
        }
        for (name in listOf("data.zip", "data.7z", "data.rar", "read.tgz", "read.tar.xz", "data.cbz", "data.000")) {
            assertFalse(name, IsolatedArchiveSourcePolicy.explicitSplit(name))
        }
    }

    @Test fun classicZipCompanionProbesAreFixedAndPreserveTheStem() {
        assertEquals(listOf("Example.z01", "Example.Z01", "Example.z001", "Example.Z001"),
            IsolatedArchiveSourcePolicy.classicFirstParts("Example.ZIP"))
        assertTrue(IsolatedArchiveSourcePolicy.classicFirstParts("example.7z").isEmpty())
        assertTrue(IsolatedArchiveSourcePolicy.classicFirstParts(".zip").isEmpty())
    }
}
