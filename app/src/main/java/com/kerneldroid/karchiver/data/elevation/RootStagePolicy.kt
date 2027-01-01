package com.kerneldroid.karchiver.data.elevation

import com.kerneldroid.karchiver.data.StoragePathAliases

internal fun isRootStagePath(path: String): Boolean =
    path.startsWith('/') && path.any { it != '/' } &&
        path.split('/').none { it == "." || it == ".." } && '\u0000' !in path

/** Only the current Android user's private application cache may receive a root-staged file. */
internal fun isPrivateRootStageDirectory(path: String, packageName: String, appUid: Int): Boolean {
    if (appUid < 10_000 || !isRootStagePath(path)) return false
    val userId = appUid / 100_000
    val roots = buildList {
        add("${StoragePathAliases.USER_DATA}/$userId/$packageName/cache")
        if (userId == 0) add("${StoragePathAliases.APP_DATA}/$packageName/cache")
    }
    return roots.any { path == it || path.startsWith("$it/") }
}

/**
 * Restricts the existing privileged staging transport to a pinned ordinary
 * file and copies no more than its verified length. The caller supplies an
 * app-owned temporary path, never an arbitrary output from an archive.
 */
internal fun rootStageCopyCommand(source: String, temporary: String, maxBytes: Long): String {
    require(maxBytes >= 0L)
    fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
    val src = quote(source)
    val tmp = quote(temporary)
    val cap = " && [ \"\$sz\" -le $maxBytes ]"
    // Test both the requested path and the opened read descriptor before any
    // bytes are consumed. Recheck length after copying, and reject pseudo-files
    // whose contents exceed their reported size. All missing/invalid metadata
    // is failure; there is deliberately no pathname-based copy fallback.
    return "( [ -f $src ] && [ ! -L $src ] && " +
        "[ \"\$(readlink -f -- $src)\" = $src ] && exec 3< $src && " +
        "[ -f /proc/self/fd/3 ] && [ \"\$(readlink /proc/self/fd/3)\" = $src ] && " +
        "sz=\$(stat -L -c %s /proc/self/fd/3) && " +
        "{ case \"\$sz\" in ''|*[!0-9]*) false;; *) true;; esac; } && " +
        "[ \"\$sz\" -ge 0 ]$cap && [ -f $tmp ] && [ ! -L $tmp ] && " +
        "head -c \"\$sz\" <&3 > $tmp && " +
        "[ \"\$(stat -c %s -- $tmp)\" = \"\$sz\" ] && " +
        "[ \"\$(stat -L -c %s /proc/self/fd/3)\" = \"\$sz\" ] && " +
        "[ \"\$(head -c 1 <&3 | wc -c)\" -eq 0 ] )"
}
