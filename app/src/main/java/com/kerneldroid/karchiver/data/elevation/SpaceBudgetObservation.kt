// SPDX-License-Identifier: GPL-3.0-only
package com.kerneldroid.karchiver.data.elevation

internal data class ElevatedSpaceIdentity(
    val actor: String, val session: Any, val device: Long, val inode: Long,
    val allocationUnit: Long, val missing: Boolean, val freshTarget: Boolean
)

internal data class ElevatedSpaceBudget(
    val identity: ElevatedSpaceIdentity,
    val availableBytes: Long
) {
    val actor get() = identity.actor
    val device get() = identity.device
    val inode get() = identity.inode
    val allocationUnit get() = identity.allocationUnit
}

/** A passive observation of a selected directory, never a general privileged path or file reader. */
internal fun spaceDirectoryAllowed(path: String, appUid: Int, serviceUid: Int): Boolean {
    if (serviceUid != 0 && serviceUid != 2000 || appUid < 10_000 || !path.startsWith('/') ||
        path.toByteArray(Charsets.UTF_8).size > 4096 || path.any(Char::isISOControl)
    ) return false
    val parts = path.removePrefix("/").split('/')
    if (parts.size !in 3..64 || parts.any {
            it.isEmpty() || it == "." || it == ".." || it.toByteArray(Charsets.UTF_8).size > 255
        }) return false
    val user = (appUid / 100_000).toString()
    if (parts.size >= 6 && parts.take(3) == listOf("storage", "emulated", user)) {
        return parts[3] == "Android" && parts[4] in setOf("data", "obb") && packageComponent(parts[5])
    }
    if (parts.size >= 5 && parts[0] == "storage" &&
        Regex("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}").matches(parts[1])) {
        return parts[2] == "Android" && parts[3] in setOf("data", "obb") && packageComponent(parts[4])
    }
    if (serviceUid != 0 || parts[0] != "data") return false
    return parts.take(3) == listOf("data", "local", "tmp") ||
        (parts.size >= 4 && parts[1] in setOf("user", "user_de") && parts[2] == user &&
            packageComponent(parts[3]))
}

private fun packageComponent(s: String) = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+").matches(s)

/** Wire values are only numbers. Use available (not total free) blocks and checked arithmetic. */
internal fun decodeSpaceBudget(actor: String, session: Any, fields: LongArray): ElevatedSpaceBudget? {
    if (fields.size != 7) return null
    val dev = fields[0]; val ino = fields[1]; val availableBlocks = fields[2]
    val total = fields[3]; val fundamental = fields[4]; val transfer = fields[5]; val state = fields[6]
    if (dev < 0L || ino == 0L || availableBlocks !in 0L..total || state !in 0L..2L ||
        listOf(fundamental, transfer).any { it !in 512L..1_048_576L || it and (it - 1L) != 0L } ||
        availableBlocks > Long.MAX_VALUE / fundamental
    ) return null
    return ElevatedSpaceBudget(
        ElevatedSpaceIdentity(actor, session, dev, ino, maxOf(fundamental, transfer), state == 0L, state != 2L),
        availableBlocks * fundamental
    )
}
