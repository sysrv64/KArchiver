package com.kerneldroid.karchiver.data.lowspace

import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.UUID

/** Create the temporary name and writable descriptor in the same operation.
 * Never create an empty file and subsequently reopen it by its mutable path. */
internal fun createMoltStagingFile(
    parent: File,
    name: String = ".karchiver-${UUID.randomUUID()}.kpart"
): Pair<File, FileChannel> {
    require(name.startsWith(".karchiver-") && name.endsWith(".kpart") && '/' !in name)
    val file = File(parent, name)
    return file to FileChannel.open(
        file.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS
    )
}
