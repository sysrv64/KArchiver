package com.kerneldroid.karchiver.presentation.browser

import java.io.File
import java.util.Locale

/**
 * Pure path and package-name validation for resolving installed app icons on direct child folders
 * inside Android/data, Android/obb, and Android/media.
 */
internal object InstalledAppIconSafety {
    private val PACKAGE_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
    private val DIGITS_REGEX = Regex("^[0-9]+$")
    private val APP_CONTAINERS = setOf("data", "obb", "media")

    fun isValidPackageName(name: String): Boolean =
        name.length in 3..255 && PACKAGE_REGEX.matches(name)

    fun extractAndroidAppFolderPackage(file: File): String? =
        extractAndroidAppFolderPackage(file.path)

    fun extractAndroidAppFolderPackage(rawPath: String): String? {
        if (rawPath.isBlank() || '\u0000' in rawPath) return null
        val rawSegments = rawPath.split('/')
        if (rawSegments.any { it == "." || it == ".." }) return null
        val segments = rawSegments.filter { it.isNotEmpty() }
        if (segments.size < 4) return null
        if (!segments[segments.size - 3].equals("Android", ignoreCase = true)) return null
        if (segments[segments.size - 2].lowercase(Locale.ROOT) !in APP_CONTAINERS) return null

        val prefix = segments.subList(0, segments.size - 3)
        val validRoot = when {
            prefix == listOf("sdcard") -> true
            prefix == listOf("mnt", "sdcard") -> true
            prefix.size == 3 && prefix[0] == "storage" && prefix[1] == "emulated" &&
                DIGITS_REGEX.matches(prefix[2]) -> true
            prefix == listOf("storage", "self", "primary") -> true
            prefix.size == 2 && prefix[0] == "storage" &&
                prefix[1] != "emulated" && prefix[1] != "self" -> true
            else -> false
        }
        if (!validRoot) return null

        val candidate = segments.last()
        return candidate.takeIf(::isValidPackageName)
    }
}
