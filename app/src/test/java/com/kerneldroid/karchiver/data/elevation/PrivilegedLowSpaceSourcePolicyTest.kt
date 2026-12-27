package com.kerneldroid.karchiver.data.elevation

import com.kerneldroid.karchiver.data.lowspace.LowSpaceFormatDetector
import java.util.Locale
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class PrivilegedLowSpaceSourcePolicyTest {
    @Test
    fun acceptsOnlyArchiveOnTheOwnersEmulatedExternalStorage() {
        assertNotNull(lowSpaceSourceComponents("/storage/emulated/0/Android/data/com.example/files/backup.ZIP", 10_001))
        assertNotNull(lowSpaceSourceComponents("/storage/emulated/10/Android/obb/com.example/maps.tar", 1_010_001))
        assertNotNull(lowSpaceSourceComponents("/storage/emulated/0/Android/obb/com.example/comics.cbz", 10_001))
        assertNull(lowSpaceSourceComponents("/storage/emulated/10/Android/obb/com.example/maps.tar", 10_001))
        assertNull(lowSpaceSourceComponents("/storage/ABCD-1234/Android/data/com.example/files/backup.zip", 10_001))
    }

    @Test
    fun supportsExactlyTheMoltArchiveNameFamiliesInTheSameOwnerDirectories() {
        val suffixes = listOf(
            "zip", "cbz", "tar", "rar", "cbr", "7z",
            "tar.gz", "tgz", "tar.bz2", "tbz2", "tbz", "tar.xz", "txz",
            "tar.zst", "tzst", "tar.lz4", "tlz4", "gz", "bz2", "xz", "zst", "lz4"
        )
        for (suffix in suffixes) {
            for (name in listOf("sample.$suffix", "sample.${suffix.uppercase(Locale.ROOT)}")) {
                assertTrue(name, LowSpaceFormatDetector.supportsName(name))
                assertNotNull(name, lowSpaceSourceComponents(
                    "/storage/emulated/0/Android/data/com.example/files/$name", 10_001
                ))
                assertNotNull(name, lowSpaceSourceComponents(
                    "/storage/emulated/10/Android/obb/com.example/$name", 1_010_001
                ))
                assertNull(name, lowSpaceSourceComponents(
                    "/storage/emulated/10/Android/obb/com.example/$name", 10_001
                ))
            }
        }
    }

    @Test
    fun refusesNonMoltSuffixesAndExtensionLookalikes() {
        for (name in listOf(
            "archive.gz.old", "backup.z01", "archive.apk", "archive.jar",
            "archive.cbrx", "archive.gzip", "archive.zip ", "archive.tar.zstd", "zip",
            "archive.tar.gz/", "archive.rar\u0000"
        )) {
            assertFalse(name, LowSpaceFormatDetector.supportsName(name))
            assertNull(name, lowSpaceSourceComponents(
                "/storage/emulated/0/Android/data/com.example/files/$name", 10_001
            ))
        }
    }

    @Test
    fun numberedArchiveCandidatesAreNeverBrokerSources() {
        // The format detector admits the first part for the direct Molt
        // profile, not as a single descriptor supplied by an elevated broker.
        for (name in listOf("archive.7z.001", "archive.zip.001", "archive.part1.rar", "archive.PART001.RAR")) {
            assertTrue(name, LowSpaceFormatDetector.supportsName(name))
        }
        for (name in listOf(
            "archive.7z.001", "archive.zip.001", "archive.7z.002", "archive.zip.002",
            "archive.part1.rar", "archive.PART001.RAR", "archive.part02.rar"
        )) {
            assertNull(name, lowSpaceSourceComponents(
                "/storage/emulated/0/Android/data/com.example/files/$name", 10_001
            ))
        }
    }

    @Test
    fun newSuffixesDoNotExpandPathsOrBypassComponentSafety() {
        val base = "/storage/emulated/0/Android/data/com.example"
        for (path in listOf(
            "$base/../com.other/archive.rar", "$base/.//sample.7z", "$base/./sample.tgz",
            "$base/other\nfolder/archive.xz", "$base/" + "a".repeat(256) + ".bz2",
            "$base/" + "d/".repeat(65) + "archive.tar.lz4",
            "/storage/emulated/0/Android/obb/com..example/archive.tzst",
            "/storage/emulated/0/Android/data/com.example.1/maps.7z",
            "/storage/emulated/1/Android/data/com.example/archive.7z",
            "/storage/AB-CD/Android/obb/com.example/archive.tgz",
            "/data/user/0/com.example/archive.tar.xz",
            "/storage/emulated/0/Download/anything.rar"
        )) {
            assertNull(path, lowSpaceSourceComponents(path, 10_001))
        }
    }

    @Test
    fun refusesUnsupportedRootsAliasesAndAmbiguousNames() {
        assertNull(lowSpaceSourceComponents("/sdcard/Android/data/com.example/files/backup.zip", 10_001))
        assertNull(lowSpaceSourceComponents("/data/user/0/com.example/files/backup.zip", 10_001))
        assertNull(lowSpaceSourceComponents("/storage/emulated/0/Download/backup.zip", 10_001))
        assertNull(lowSpaceSourceComponents("/storage/emulated/0/Android/data/com.example/files//backup.zip", 10_001))
        assertNull(lowSpaceSourceComponents("/storage/emulated/0/Android/data/com.example/files/./backup.zip", 10_001))
        assertNull(lowSpaceSourceComponents("/storage/emulated/0/Android/data/com.example/files/backup.zip", 2000))
        assertNull(lowSpaceSourceComponents("/storage/emulated/0/Android/data/com.example/files/backup.zip", 0))
    }
}
