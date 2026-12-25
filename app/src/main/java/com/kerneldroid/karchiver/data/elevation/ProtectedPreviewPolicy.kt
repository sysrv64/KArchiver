package com.kerneldroid.karchiver.data.elevation

/** Passive previews may read only files inside the requesting user's protected external tree.
 * SAF remains responsible for its independently granted documents (including other volumes). */
internal fun protectedPreviewPath(path: String, appUid: Int): Boolean {
    if (appUid < 10_000 || !path.startsWith('/') ||
        path.toByteArray(Charsets.UTF_8).size > 4096 || path.any(Char::isISOControl)
    ) return false
    val parts = path.removePrefix("/").split('/')
    return parts.size in 7..64 &&
        parts.none { it.isEmpty() || it == "." || it == ".." || it.toByteArray(Charsets.UTF_8).size > 255 } &&
        parts[0] == "storage" && parts[1] == "emulated" && parts[2] == (appUid / 100_000).toString() &&
        parts[3] == "Android" && parts[4] in setOf("data", "obb") &&
        Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+").matches(parts[5])
}
