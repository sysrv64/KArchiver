package com.kerneldroid.karchiver.data

import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

internal fun isStillEmptyFile(file: File): Boolean = runCatching {
    val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    attrs.isRegularFile && attrs.size() == 0L
}.getOrDefault(false)

/**
 * Undoing a copy is a delete. Before deleting any selected tree, verify that
 * each remaining payload is still present in its source, byte for byte.
 * This is intentionally done only on explicit undo, on the I/O dispatcher.
 */
internal fun verifiedCopyTargets(
    pairs: List<Pair<File, File>>,
    isCancelled: () -> Boolean = { false }
): List<File> {
    val buffers = Pair(ByteArray(COPY_BUFFER_SIZE), ByteArray(COPY_BUFFER_SIZE))
    val targets = ArrayList<File>()
    for ((original, copy) in pairs) {
        checkTransferActive(isCancelled)
        val root = copy.toPath()
        if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) continue
        val source = original.toPath()
        fun counterpart(path: Path) = if (path == root) source else source.resolve(root.relativize(path))
        fun modified(): Nothing = throw IOException("Copy or source changed: ${copy.name}")

        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                checkTransferActive(isCancelled)
                if (!Files.isDirectory(counterpart(dir), LinkOption.NOFOLLOW_LINKS)) modified()
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                checkTransferActive(isCancelled)
                val from = counterpart(file)
                if (attrs.isSymbolicLink) {
                    if (!Files.isSymbolicLink(from) || Files.readSymbolicLink(from) != Files.readSymbolicLink(file)) modified()
                } else {
                    if (!attrs.isRegularFile || !Files.isRegularFile(from, LinkOption.NOFOLLOW_LINKS)) modified()
                    val before = Files.readAttributes(from, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    if (before.size() != attrs.size()) modified()
                    Files.newInputStream(file).use { actual ->
                        DataInputStream(Files.newInputStream(from)).use { expected ->
                            while (true) {
                                checkTransferActive(isCancelled)
                                val count = actual.read(buffers.first)
                                if (count < 0) break
                                if (count == 0) modified()
                                expected.readFully(buffers.second, 0, count)
                                if (!buffers.first.contentEquals(buffers.second)) modified()
                            }
                            if (expected.read() != -1) modified()
                        }
                    }
                    checkSourceUnchanged(from, before)
                    checkSourceUnchanged(file, attrs)
                }
                return FileVisitResult.CONTINUE
            }
        })
        targets.add(copy)
    }
    checkTransferActive(isCancelled)
    return targets
}
