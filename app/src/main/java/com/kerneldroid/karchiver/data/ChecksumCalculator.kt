package com.kerneldroid.karchiver.data

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class FileChecksums(
    val md5: String,
    val sha1: String,
    val sha256: String,
    val bytesRead: Long
)

object ChecksumCalculator {
    const val BUFFER_SIZE: Int = 256 * 1024

    suspend fun compute(
        file: File,
        onProgress: ((bytesRead: Long, totalBytes: Long) -> Unit)? = null
    ): FileChecksums = withContext(Dispatchers.IO) {
        val totalBytes = file.length()
        file.inputStream().use { input ->
            compute(input, totalBytes, onProgress)
        }
    }

    suspend fun compute(
        input: InputStream,
        totalBytes: Long = -1L,
        onProgress: ((bytesRead: Long, totalBytes: Long) -> Unit)? = null
    ): FileChecksums {
        val md5 = MessageDigest.getInstance("MD5")
        val sha1 = MessageDigest.getInstance("SHA-1")
        val sha256 = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_SIZE)
        var totalRead = 0L

        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer)
            if (read <= 0) break
            md5.update(buffer, 0, read)
            sha1.update(buffer, 0, read)
            sha256.update(buffer, 0, read)
            totalRead += read
            onProgress?.invoke(totalRead, totalBytes)
        }

        return FileChecksums(
            md5 = md5.digest().toHex(),
            sha1 = sha1.digest().toHex(),
            sha256 = sha256.digest().toHex(),
            bytesRead = totalRead
        )
    }

    fun matchesHash(expectedHex: String, actualHex: String): Boolean {
        val expected = normalizeHex(expectedHex)
        val actual = normalizeHex(actualHex)
        if (expected.isEmpty() || actual.isEmpty()) return false
        return expected.equals(actual, ignoreCase = true)
    }

    private fun normalizeHex(raw: String): String =
        raw.trim().filterNot { it.isWhitespace() || it == ':' }

    private fun ByteArray.toHex(): String {
        val chars = "0123456789abcdef"
        val out = CharArray(size * 2)
        for (i in indices) {
            val value = this[i].toInt() and 0xFF
            out[i * 2] = chars[value ushr 4]
            out[i * 2 + 1] = chars[value and 0x0F]
        }
        return String(out)
    }
}
