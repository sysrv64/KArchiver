package com.kerneldroid.karchiver.data

import android.content.Context
import android.os.StatFs
import com.kerneldroid.karchiver.data.storage.loadAppVolumes
import java.io.File
import java.util.Locale

data class VolumeStats(
    val label: String,
    val path: String,
    val freeBytes: Long,
    val totalBytes: Long
) {
    val usedBytes: Long get() = (totalBytes - freeBytes).coerceAtLeast(0)
    val usedFraction: Float get() = if (totalBytes > 0) usedBytes.toFloat() / totalBytes else 0f
}

fun loadVolumeStats(context: Context): List<VolumeStats> {
    val volumes = mutableListOf<VolumeStats>()
    for (appVolume in loadAppVolumes(context)) {
        statOf(appVolume.label, appVolume.root)?.let { volumes += it }
    }
    return volumes
}

fun formatBytes(bytes: Long): String {
    if (bytes < 1000L) return "$bytes B"
    val kb = bytes / 1000.0
    if (kb < 1000.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1000.0
    if (mb < 1000.0) return String.format(Locale.US, "%.1f MB", mb)
    val gb = mb / 1000.0
    return String.format(Locale.US, "%.2f GB", gb)
}

private fun statOf(label: String, root: File): VolumeStats? {
    return try {
        if (!root.exists()) return null
        val stat = StatFs(root.absolutePath)
        VolumeStats(label, root.absolutePath, stat.availableBytes, stat.totalBytes)
    } catch (_: Exception) {
        null
    }
}
