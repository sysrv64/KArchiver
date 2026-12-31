package com.kerneldroid.karchiver.data.archive

import java.util.concurrent.ConcurrentHashMap

/**
 * In-process volatile password store keyed by archive task ID.
 * Avoids passing plaintext passwords through Android Intent extras / IPC parcels.
 */
object PasswordVault {

    private val vault = ConcurrentHashMap<Long, CharArray>()

    fun put(taskId: Long, password: String) {
        putOwned(taskId, password.toCharArray())
    }

    /** The caller retains ownership; the task vault owns only its copy. */
    fun putChars(taskId: Long, password: CharArray) {
        putOwned(taskId, password.copyOf())
    }

    private fun putOwned(taskId: Long, copy: CharArray) {
        try {
            val previous = vault.put(taskId, copy)
            wipeChars(previous)
        } catch (failure: Throwable) {
            wipeChars(copy)
            throw failure
        }
    }

    fun take(taskId: Long): CharArray? = vault.remove(taskId)

    fun wipe(taskId: Long) {
        wipeChars(vault.remove(taskId))
    }

    fun wipeChars(chars: CharArray?) {
        chars?.fill('\u0000')
    }

    fun wipeAll() {
        val keys = vault.keys.toList()
        for (id in keys) {
            wipe(id)
        }
    }
}
