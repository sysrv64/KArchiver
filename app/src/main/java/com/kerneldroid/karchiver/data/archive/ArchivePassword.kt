package com.kerneldroid.karchiver.data.archive

/**
 * Owned, in-memory archive credential. Never serializable or printable.
 * Closing the session invalidates future reads, while existing operations
 * use independent, explicitly cleared snapshots.
 *
 * This limits lifetime of the copies we own. Android text input and the
 * caller's original String, JVM/OS copies, and native libraries are outside
 * the guarantees of this class.
 */
class ArchivePassword private constructor(private var chars: CharArray?) : AutoCloseable {

    @Synchronized
    fun copyChars(): CharArray =
        checkNotNull(chars) { "Archive password is no longer available" }.copyOf()

    @Synchronized
    internal fun duplicate(): ArchivePassword =
        ArchivePassword(checkNotNull(chars) { "Archive password is no longer available" }.copyOf())

    @Synchronized
    override fun close() {
        chars?.fill('\u0000')
        chars = null
    }

    override fun toString(): String = "ArchivePassword([redacted])"

    companion object {
        fun fromInput(value: String): ArchivePassword? =
            if (value.isEmpty()) null else ArchivePassword(value.toCharArray())

        fun copyOf(value: CharArray): ArchivePassword? =
            if (value.isEmpty()) null else ArchivePassword(value.copyOf())
    }
}

/** Use a detached credential snapshot for exactly one suspended operation. */
internal suspend fun <T> ArchivePassword?.withChars(block: suspend (CharArray?) -> T): T {
    val snapshot = this?.copyChars()
    try {
        return block(snapshot)
    } finally {
        snapshot?.fill('\u0000')
    }
}
