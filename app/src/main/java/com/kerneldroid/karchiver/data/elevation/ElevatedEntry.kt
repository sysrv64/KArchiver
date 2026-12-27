package com.kerneldroid.karchiver.data.elevation

import java.io.File

data class ElevatedEntry(
    val file: File,
    val isDirectory: Boolean,
    val size: Long,
    val modified: Long,
    val mode: Int,
    /** Null when a legacy/names-only source did not provide link metadata. */
    val symbolicLink: Boolean? = null
)
