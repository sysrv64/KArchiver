package com.kerneldroid.karchiver.presentation.browser

import java.io.InputStream
import java.io.OutputStream

/** Bound staging to an already selected regular document, never copy a directory or walk a tree. */
internal fun copyGlimpseBytes(
    input: InputStream,
    output: OutputStream,
    expected: Long,
    limit: Long,
    checkActive: () -> Unit
): Boolean {
    if (expected !in 1..limit) return false
    var copied = 0L
    val buffer = ByteArray(64 * 1024)
    while (true) {
        checkActive()
        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), expected - copied + 1).toInt())
        if (n < 0) return copied == expected
        if (n == 0 || n > expected - copied) return false
        output.write(buffer, 0, n)
        copied += n
    }
}

internal const val GLIMPSE_MAX_IMAGE = 32L * 1024 * 1024
internal const val GLIMPSE_MAX_PACKAGE = 128L * 1024 * 1024
internal const val GLIMPSE_MAX_VIDEO_STAGE = 128L * 1024 * 1024
