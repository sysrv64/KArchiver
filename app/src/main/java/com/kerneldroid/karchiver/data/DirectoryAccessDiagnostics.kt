package com.kerneldroid.karchiver.data

import android.os.Build
import android.os.Environment
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.kerneldroid.karchiver.BuildConfig
import com.kerneldroid.karchiver.data.elevation.ElevatedScopes
import com.kerneldroid.karchiver.data.elevation.isAndroidDataOrObbPath
import com.kerneldroid.karchiver.data.elevation.isAndroidSystemPath
import com.kerneldroid.karchiver.data.elevation.isShizukuBlocked
import java.io.File
import java.util.Locale
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException

enum class DirectoryAccessReason {
    ANDROID_DATA_SCOPED_STORAGE,
    ELEVATED_SCOPE_DISABLED,
    SHIZUKU_SELINUX_APP_PRIVATE,
    MISSING_ALL_FILES_PERMISSION,
    ELEVATED_REQUIRED_SYSTEM,
    ELEVATED_BACKEND_UNAVAILABLE,
    POSIX_PERMISSION_DENIED,
    DIRECTORY_NOT_FOUND,
    NOT_A_DIRECTORY,
    IO_ERROR
}

data class DirectoryAccessIssue(
    val reason: DirectoryAccessReason,
    val errnoName: String? = null,
    val detail: String? = null,
    val backendName: String? = null,
    val highlightKey: String? = null
)

data class DirectoryListingResult(
    val items: List<FileItem>,
    val accessIssue: DirectoryAccessIssue? = null
)

internal data class DirectoryOsProbe(
    val exists: Boolean,
    val isDirectory: Boolean,
    val errno: Int? = null,
    val errnoName: String? = null,
    val modeOctal: Int? = null,
    val uid: Int? = null,
    val rawMessage: String? = null
)

internal fun backendDisplayName(elevationMode: String): String? = when (elevationMode) {
    "root" -> "Root"
    "shizuku" -> "Shizuku"
    "nightzuku" -> "Nightzuku"
    else -> null
}

internal fun isExternalStoragePath(path: String): Boolean {
    return path == StoragePathAliases.LEGACY_EXTERNAL ||
        path.startsWith("${StoragePathAliases.LEGACY_EXTERNAL}/") ||
        path == "/storage/emulated" ||
        path.startsWith("/storage/emulated/") ||
        path.startsWith("/mnt/sdcard")
}

internal fun isOwnAppExternalDataPath(path: String, packageName: String = BuildConfig.APPLICATION_ID): Boolean {
    val norm = path.replace(Regex("/+"), "/").trimEnd('/')
    return norm.endsWith("/Android/data/$packageName", ignoreCase = true) ||
        norm.contains("/Android/data/$packageName/", ignoreCase = true) ||
        norm.endsWith("/Android/obb/$packageName", ignoreCase = true) ||
        norm.contains("/Android/obb/$packageName/", ignoreCase = true)
}

internal fun formatPosixModeShort(modeOctal: Int): String {
    val bits = intArrayOf(0x100, 0x80, 0x40, 0x20, 0x10, 0x8, 0x4, 0x2, 0x1)
    val chars = charArrayOf('r', 'w', 'x', 'r', 'w', 'x', 'r', 'w', 'x')
    val sym = buildString(9) {
        for (i in bits.indices) {
            append(if (modeOctal and bits[i] != 0) chars[i] else '-')
        }
    }
    return String.format(Locale.US, "%04o (%s)", modeOctal and 0xFFF, sym)
}

internal fun probeDirectoryAccess(dir: File): DirectoryOsProbe {
    var modeOctal: Int? = null
    var uid: Int? = null
    var exists = runCatching { dir.exists() }.getOrDefault(false)
    var isDir = runCatching { dir.isDirectory }.getOrDefault(false)
    var errno: Int? = null
    var errnoName: String? = null
    var rawMessage: String? = null

    try {
        val st = Os.stat(dir.absolutePath)
        exists = true
        isDir = OsConstants.S_ISDIR(st.st_mode)
        modeOctal = st.st_mode and 0xFFF
        uid = st.st_uid
    } catch (e: ErrnoException) {
        errno = e.errno
        errnoName = errnoCodeName(e.errno)
        rawMessage = e.message
        if (e.errno == OsConstants.ENOENT) {
            exists = false
            isDir = false
        } else if (e.errno == OsConstants.ENOTDIR) {
            isDir = false
        }
    } catch (_: Throwable) {
        // Non-Android JVM test environment
    }

    if (errno == null) {
        try {
            Os.access(dir.absolutePath, OsConstants.R_OK or OsConstants.X_OK)
        } catch (e: ErrnoException) {
            errno = e.errno
            errnoName = errnoCodeName(e.errno)
            rawMessage = e.message
        } catch (_: Throwable) {
            // Non-Android JVM test environment
        }
    }

    if (errno == null) {
        try {
            Files.newDirectoryStream(dir.toPath()).use { /* probe only */ }
        } catch (e: AccessDeniedException) {
            errnoName = "EACCES"
            rawMessage = e.message
        } catch (e: NoSuchFileException) {
            exists = false
            isDir = false
            errnoName = "ENOENT"
            rawMessage = e.message
        } catch (e: NotDirectoryException) {
            isDir = false
            errnoName = "ENOTDIR"
            rawMessage = e.message
        } catch (e: Throwable) {
            rawMessage = e.message
        }
    }

    return DirectoryOsProbe(
        exists = exists,
        isDirectory = isDir,
        errno = errno,
        errnoName = errnoName,
        modeOctal = modeOctal,
        uid = uid,
        rawMessage = rawMessage
    )
}

internal fun errnoCodeName(errno: Int): String = try {
    OsConstants.errnoName(errno) ?: "errno=$errno"
} catch (_: Throwable) {
    "errno=$errno"
}

internal fun hasAllFilesPermissionSafe(): Boolean {
    return try {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()
    } catch (_: Throwable) {
        true
    }
}

internal fun classifyDirectoryAccessIssue(
    path: String,
    probe: DirectoryOsProbe,
    elevationMode: String,
    scopes: ElevatedScopes,
    elevatedUid: Int?,
    hasAllFilesPermission: Boolean,
    elevatedAttempted: Boolean
): DirectoryAccessIssue {
    val backend = backendDisplayName(elevationMode)
    val detailParts = buildList {
        probe.errnoName?.let { add(it) }
        probe.modeOctal?.let { add("mode ${formatPosixModeShort(it)}") }
        probe.uid?.let { add("uid $it") }
    }
    val detail = detailParts.joinToString(" · ").ifEmpty { probe.rawMessage?.takeIf { it.isNotBlank() } }

    if (probe.errnoName == "ENOTDIR") {
        return DirectoryAccessIssue(
            reason = DirectoryAccessReason.NOT_A_DIRECTORY,
            errnoName = probe.errnoName,
            detail = detail,
            backendName = backend
        )
    }

    val androidData = isAndroidDataOrObbPath(path) && !isOwnAppExternalDataPath(path)
    val system = isAndroidSystemPath(path)
    // Android may hide protected paths from unprivileged stat. Keep the raw
    // errno for diagnostics, but identify the disabled policy in the badge.
    val disabledScope = when {
        elevationMode == "off" || elevatedAttempted -> null
        androidData && !scopes.androidData -> "androidData"
        system && !scopes.systemPaths -> "systemPaths"
        else -> null
    }
    if (disabledScope != null) {
        return DirectoryAccessIssue(
            reason = DirectoryAccessReason.ELEVATED_SCOPE_DISABLED,
            errnoName = probe.errnoName,
            detail = "SCOPE_DISABLED",
            backendName = backend,
            highlightKey = disabledScope
        )
    }
    if (probe.errnoName == "ENOENT") {
        return DirectoryAccessIssue(DirectoryAccessReason.DIRECTORY_NOT_FOUND, probe.errnoName, detail)
    }

    if ((elevationMode == "shizuku" || elevationMode == "nightzuku") &&
        elevatedUid != 0 &&
        isShizukuBlocked(path)
    ) {
        return DirectoryAccessIssue(
            reason = DirectoryAccessReason.SHIZUKU_SELINUX_APP_PRIVATE,
            errnoName = probe.errnoName ?: "EACCES",
            detail = detail,
            backendName = backend
        )
    }

    if (androidData || system) {
        val reason = when {
            elevationMode != "off" -> DirectoryAccessReason.ELEVATED_BACKEND_UNAVAILABLE
            androidData -> DirectoryAccessReason.ANDROID_DATA_SCOPED_STORAGE
            else -> DirectoryAccessReason.ELEVATED_REQUIRED_SYSTEM
        }
        return DirectoryAccessIssue(reason, probe.errnoName, detail, backend, highlightKey = "backend")
    }

    if (isExternalStoragePath(path) && !hasAllFilesPermission) {
        return DirectoryAccessIssue(
            reason = DirectoryAccessReason.MISSING_ALL_FILES_PERMISSION,
            errnoName = probe.errnoName ?: "EACCES",
            detail = detail,
            backendName = null
        )
    }

    if (probe.errnoName == "EACCES" || probe.errnoName == "EPERM") {
        return DirectoryAccessIssue(
            reason = DirectoryAccessReason.POSIX_PERMISSION_DENIED,
            errnoName = probe.errnoName,
            detail = detail,
            backendName = backend
        )
    }

    return DirectoryAccessIssue(
        reason = if (probe.exists && probe.isDirectory) {
            DirectoryAccessReason.POSIX_PERMISSION_DENIED
        } else {
            DirectoryAccessReason.IO_ERROR
        },
        errnoName = probe.errnoName,
        detail = detail,
        backendName = backend
    )
}
