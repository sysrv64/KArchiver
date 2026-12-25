package com.kerneldroid.karchiver.data

import android.content.Context
import android.media.MediaScannerConnection
import java.io.File
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files

object MediaScanHelper {

    private const val DEFAULT_MAX_ENTRIES = 2000
    private const val BATCH_SIZE = 200

    /**
     * Collect absolute paths in breadth-first order. Count queued directories
     * against the same cap as results. Never load and sort a whole large folder
     * to schedule a bounded, best-effort refresh after a completed operation.
     */
    fun collectScanPaths(target: File, maxEntries: Int = DEFAULT_MAX_ENTRIES): List<String> {
        if (!target.exists() || isSymlink(target)) return emptyList()
        val limit = maxEntries.coerceAtLeast(1)
        val out = LinkedHashSet<String>()
        val queue = ArrayDeque<File>()
        queue.addLast(target)
        while (queue.isNotEmpty() && out.size < limit) {
            val cur = queue.removeFirst()
            if (isSymlink(cur)) continue
            out.add(cur.absolutePath)
            if (out.size + queue.size >= limit || !cur.isDirectory) continue
            try {
                Files.newDirectoryStream(cur.toPath()).use { children ->
                    for (entry in children) {
                        val child = entry.toFile()
                        if (isSymlink(child)) continue
                        queue.addLast(child)
                        if (out.size + queue.size >= limit) break
                    }
                }
            } catch (_: DirectoryIteratorException) {
                // A removable drive may disappear while the listing is being read.
            } catch (_: IOException) {
                // Keep the paths that were available.
            } catch (_: SecurityException) {
                // The provider may no longer allow the listing.
            }
        }
        target.parentFile?.takeIf { out.size < limit && it.isDirectory && !isSymlink(it) }?.let {
            out.add(it.absolutePath)
        }
        return out.toList()
    }

    fun scanTree(context: Context, target: File, maxEntries: Int = DEFAULT_MAX_ENTRIES) {
        val paths = collectScanPaths(target, maxEntries)
        if (paths.isEmpty()) return
        val appContext = context.applicationContext
        for (chunk in paths.chunked(BATCH_SIZE)) {
            try {
                MediaScannerConnection.scanFile(appContext, chunk.toTypedArray(), null, null)
            } catch (e: Exception) {
                com.kerneldroid.karchiver.data.log.KLog.w("MediaScan", "scanTree failed for ${target.absolutePath}", e)
            }
        }
    }

    fun scanPaths(context: Context, paths: List<String>) {
        if (paths.isEmpty()) return
        val appContext = context.applicationContext
        for (chunk in paths.distinct().chunked(BATCH_SIZE)) {
            try {
                MediaScannerConnection.scanFile(appContext, chunk.toTypedArray(), null, null)
            } catch (e: Exception) {
                com.kerneldroid.karchiver.data.log.KLog.w("MediaScan", "scanPaths failed for ${chunk.size} paths", e)
            }
        }
    }

    private fun isSymlink(file: File): Boolean = try {
        Files.isSymbolicLink(file.toPath())
    } catch (_: Exception) {
        false
    }
}
