package com.kerneldroid.karchiver.data

import android.system.StructStat
import java.lang.ref.WeakReference
import java.security.MessageDigest

internal data class LocalFileIdentity(
    val device: Long,
    val inode: Long,
    val size: Long,
    val modifiedSeconds: Long
) {
    fun sameFileAs(other: LocalFileIdentity): Boolean =
        device == other.device && inode == other.inode
}

internal data class ExternalEditBinding(
    val path: String,
    val identity: LocalFileIdentity,
    val contentSha256: String
)

internal class SessionBindings<K : Any, V : Any> {
    private class Entry<K : Any, V : Any>(val key: WeakReference<K>, var value: V)

    private val entries = ArrayList<Entry<K, V>>()

    @Synchronized
    fun get(key: K): V? {
        purge()
        return entries.firstOrNull { it.key.get() === key }?.value
    }

    @Synchronized
    fun put(key: K, value: V) {
        purge()
        val existing = entries.firstOrNull { it.key.get() === key }
        if (existing != null) existing.value = value else entries += Entry(WeakReference(key), value)
    }

    @Synchronized
    fun size(): Int {
        purge()
        return entries.size
    }

    private fun purge() {
        entries.removeAll { it.key.get() == null }
    }
}

internal object ExternalLocalDocuments {

    fun identityOf(stat: StructStat): LocalFileIdentity =
        LocalFileIdentity(
            device = stat.st_dev,
            inode = stat.st_ino,
            size = stat.st_size,
            modifiedSeconds = stat.st_mtime
        )

    fun sharedStoragePath(descriptorPath: String, primaryRoot: String): String? {
        val root = primaryRoot.trimEnd('/')
        if (root.isEmpty() || !root.startsWith("/")) return null
        if (descriptorPath.indexOf('\u0000') >= 0 || descriptorPath.endsWith(" (deleted)")) return null
        if (!descriptorPath.startsWith("$root/")) return null
        val segments = descriptorPath.removePrefix("$root/").split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        if (segments.first().equals("Android", ignoreCase = true)) return null
        return descriptorPath
    }

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
