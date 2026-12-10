package com.kerneldroid.karchiver.data

import android.content.Context
import android.media.MediaScannerConnection
import java.io.File
import java.nio.file.Files

object MediaScanHelper {

    private const val DEFAULT_MAX_ENTRIES = 2000
    private const val BATCH_SIZE = 200

    /**
     * Collects canonical paths for [target] and (if it is a directory) its descendants
     * in breadth-first order so top-level folders and files are always indexed first.
     * Symlinks are skipped to avoid cycles.
     */
    fun collectScanPaths(target: File, maxEntries: Int = DEFAULT_MAX_ENTRIES): List<String> {
        if (!target.exists()) return emptyList()
        val limit = maxEntries.coerceAtLeast(1)
        val out = LinkedHashSet<String>()
        if (target.isFile) {
            out.add(target.absolutePath)
            target.parentFile?.takeIf { it.isDirectory }?.let { out.add(it.absolutePath) }
            return out.toList()
        }
        val queue = ArrayDeque<File>()
        queue.addLast(target)
        while (queue.isNotEmpty() && out.size < limit) {
            val cur = queue.removeFirst()
            if (isSymlink(cur)) continue
            out.add(cur.absolutePath)
            if (cur.isDirectory) {
                val children = cur.listFiles() ?: continue
                children.sortBy { it.name }
                for (child in children) {
                    if (out.size >= limit) break
                    if (isSymlink(child)) continue
                    if (child.isDirectory) {
                        queue.addLast(child)
                    } else {
                        out.add(child.absolutePath)
                    }
                }
            }
        }
        target.parentFile?.takeIf { it.isDirectory && out.size < limit }?.let {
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
            } catch (_: Throwable) {
            }
        }
    }

    fun scanPaths(context: Context, paths: List<String>) {
        if (paths.isEmpty()) return
        val appContext = context.applicationContext
        for (chunk in paths.distinct().chunked(BATCH_SIZE)) {
            try {
                MediaScannerConnection.scanFile(appContext, chunk.toTypedArray(), null, null)
            } catch (_: Throwable) {
            }
        }
    }

    private fun isSymlink(file: File): Boolean = try {
        Files.isSymbolicLink(file.toPath())
    } catch (_: Throwable) {
        false
    }
}
