package com.kerneldroid.karchiver.data.elevation

import com.kerneldroid.karchiver.data.StoragePathAliases
import java.io.File

enum class Cap { READ_PROTECTED, WRITE_PROTECTED }

fun capsFor(mode: String): Set<Cap> = when (mode) {
    "root" -> setOf(Cap.READ_PROTECTED, Cap.WRITE_PROTECTED)
    "shizuku", "nightzuku" -> setOf(Cap.READ_PROTECTED)
    else -> emptySet()
}

private val SHIZUKU_BLOCKED_PREFIXES = listOf("${StoragePathAliases.APP_DATA}/", "${StoragePathAliases.USER_DATA}/")

fun isShizukuBlocked(path: String): Boolean {
    val absolute = File(path).absolutePath
    if (absolute == StoragePathAliases.APP_DATA || absolute == StoragePathAliases.USER_DATA) return true
    return SHIZUKU_BLOCKED_PREFIXES.any { absolute.startsWith(it) }
}

fun requireCaps(path: File, mode: String, shizukuUid: Int? = null) {
    if (mode != "shizuku" && mode != "nightzuku") return
    if (shizukuUid == 0) return
    if (isShizukuBlocked(path.absolutePath)) {
        val backend = if (mode == "nightzuku") "Nightzuku" else "Shizuku"
        error("$backend cannot access app-private data (SELinux policy). Use Root.")
    }
}
