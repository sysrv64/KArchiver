package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.BuildConfig
import com.kerneldroid.karchiver.data.elevation.ElevatedScopes
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectoryAccessDiagnosticsTest {

    @Test
    fun androidDataWithoutElevationReportsScopedStorage() {
        val issue = classifyDirectoryAccessIssue(
            path = "/storage/emulated/0/Android/data",
            probe = DirectoryOsProbe(exists = true, isDirectory = true, errnoName = "EACCES"),
            elevationMode = "off",
            scopes = ElevatedScopes(),
            elevatedUid = null,
            hasAllFilesPermission = true,
            elevatedAttempted = false
        )
        assertEquals(DirectoryAccessReason.ANDROID_DATA_SCOPED_STORAGE, issue.reason)
        assertEquals("EACCES", issue.errnoName)
    }

    @Test
    fun androidDataWithDisabledScopeReportsScopeDisabled() {
        val issue = classifyDirectoryAccessIssue(
            path = "/storage/emulated/0/Android/obb",
            probe = DirectoryOsProbe(exists = true, isDirectory = true, errnoName = "EACCES"),
            elevationMode = "shizuku",
            scopes = ElevatedScopes(androidData = false, systemPaths = false),
            elevatedUid = 2000,
            hasAllFilesPermission = true,
            elevatedAttempted = false
        )
        assertEquals(DirectoryAccessReason.ELEVATED_SCOPE_DISABLED, issue.reason)
        assertEquals("Shizuku", issue.backendName)
    }

    @Test
    fun dataDataWithShizukuNonRootReportsSelinuxBlock() {
        val issue = classifyDirectoryAccessIssue(
            path = "/data/data",
            probe = DirectoryOsProbe(exists = true, isDirectory = true, errnoName = "EACCES", modeOctal = 0x1C0, uid = 1000),
            elevationMode = "shizuku",
            scopes = ElevatedScopes(androidData = true, systemPaths = true),
            elevatedUid = 2000,
            hasAllFilesPermission = true,
            elevatedAttempted = true
        )
        assertEquals(DirectoryAccessReason.SHIZUKU_SELINUX_APP_PRIVATE, issue.reason)
        assertEquals("Shizuku", issue.backendName)
        assertTrue(issue.detail.orEmpty().contains("0700"))
        assertTrue(issue.detail.orEmpty().contains("uid 1000"))
    }

    @Test
    fun systemDirWithoutElevationReportsElevatedRequired() {
        val issue = classifyDirectoryAccessIssue(
            path = "/data",
            probe = DirectoryOsProbe(exists = true, isDirectory = true, errnoName = "EACCES", modeOctal = 0x1F9, uid = 1000),
            elevationMode = "off",
            scopes = ElevatedScopes(),
            elevatedUid = null,
            hasAllFilesPermission = true,
            elevatedAttempted = false
        )
        assertEquals(DirectoryAccessReason.ELEVATED_REQUIRED_SYSTEM, issue.reason)
    }

    @Test
    fun systemDirWithDisabledSystemScopeReportsScopeDisabled() {
        val issue = classifyDirectoryAccessIssue(
            path = "/system/priv-app",
            probe = DirectoryOsProbe(exists = true, isDirectory = true, errnoName = "EACCES"),
            elevationMode = "root",
            scopes = ElevatedScopes(androidData = true, systemPaths = false),
            elevatedUid = 0,
            hasAllFilesPermission = true,
            elevatedAttempted = false
        )
        assertEquals(DirectoryAccessReason.ELEVATED_SCOPE_DISABLED, issue.reason)
        assertEquals("Root", issue.backendName)
    }

    @Test
    fun externalStorageWithoutAllFilesPermissionReportsMissingPermission() {
        val issue = classifyDirectoryAccessIssue(
            path = "/storage/emulated/0/Download",
            probe = DirectoryOsProbe(exists = true, isDirectory = true, errnoName = "EACCES"),
            elevationMode = "off",
            scopes = ElevatedScopes(),
            elevatedUid = null,
            hasAllFilesPermission = false,
            elevatedAttempted = false
        )
        assertEquals(DirectoryAccessReason.MISSING_ALL_FILES_PERMISSION, issue.reason)
    }

    @Test
    fun maskedPathKeepsRawErrnoButShowsDisabledScope() {
        val probe = DirectoryOsProbe(false, false, errnoName = "ENOENT")
        for ((path, key) in listOf("/sdcard/Android/data/example" to "androidData", "/system/example" to "systemPaths")) {
            val issue = classifyDirectoryAccessIssue(
                path, probe, "nightzuku", ElevatedScopes(false, false), 2000, true, false
            )
            assertEquals("ENOENT", issue.errnoName)
            assertEquals("SCOPE_DISABLED", issue.detail)
            assertEquals(key, issue.highlightKey)
            val missing = classifyDirectoryAccessIssue(
                path, probe, "nightzuku", ElevatedScopes(true, true), 2000, true, true
            )
            assertEquals(DirectoryAccessReason.DIRECTORY_NOT_FOUND, missing.reason)
            assertEquals("ENOENT", missing.detail)
        }
    }

    @Test
    fun missingDirectoryReportsNotFound() {
        val issue = classifyDirectoryAccessIssue(
            path = "/storage/emulated/0/MissingDir",
            probe = DirectoryOsProbe(exists = false, isDirectory = false, errnoName = "ENOENT"),
            elevationMode = "off",
            scopes = ElevatedScopes(),
            elevatedUid = null,
            hasAllFilesPermission = true,
            elevatedAttempted = false
        )
        assertEquals(DirectoryAccessReason.DIRECTORY_NOT_FOUND, issue.reason)
    }

    @Test
    fun ownAppExternalDataPathIsRecognized() {
        assertTrue(isOwnAppExternalDataPath("/storage/emulated/0/Android/data/${BuildConfig.APPLICATION_ID}/files"))
    }

    @Test
    fun formatPosixModeShortUsesAsciiDigitsUnderNonUsLocale() {
        val prev = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"))
            assertEquals("0755 (rwxr-xr-x)", formatPosixModeShort(0x1ED))
            assertEquals("0644 (rw-r--r--)", formatPosixModeShort(0x1A4))
        } finally {
            Locale.setDefault(prev)
        }
    }
}
