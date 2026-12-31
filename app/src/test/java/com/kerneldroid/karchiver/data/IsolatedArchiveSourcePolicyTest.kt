package com.kerneldroid.karchiver.data

import org.junit.Assert.*
import org.junit.Test

class IsolatedArchiveSourcePolicyTest {
    @Test fun displaySandboxNeverBecomesMutationAuthorization() {
        assertTrue(ArchiveInspectionPurpose.DISPLAY.useIsolation(true))
        assertFalse(ArchiveInspectionPurpose.DISPLAY.useIsolation(false))
        assertFalse(ArchiveInspectionPurpose.EXTRACTION_CONFLICT.useIsolation(true))
        assertFalse(ArchiveInspectionPurpose.EXTRACTION_CONFLICT.useIsolation(false))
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
