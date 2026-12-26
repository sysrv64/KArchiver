// SPDX-License-Identifier: GPL-3.0-only
package com.kerneldroid.karchiver.data.space

import com.kerneldroid.karchiver.data.lowspace.NormalArchiveContents
import java.io.File
import java.nio.file.Files

/** The path is significant: a newly created leaf is not the previously inspected parent. */
internal data class DirectSpaceIdentity(
    val path: String, val parentDevice: Long, val parentInode: Long,
    val device: Long, val inode: Long, val missingLeaf: Boolean,
    val contents: SpaceStamp?
)

internal data class DirectSpaceBudget(
    val identity: DirectSpaceIdentity, val availableBytes: Long, val allocationUnit: Long
) {
    val locationIdentity: DirectSpaceIdentity get() = identity.copy(contents = null)
    val device: Long get() = identity.device
    val inode: Long get() = identity.inode
}

/** Inspect the filesystem that would actually receive the write. Never mkdir to test it.
 * A missing nested tree, mount/path change, overlapping output or ambiguous leaf has no quote.
 * For a nonempty target, show a tree estimate only when every existing top-level name is
 * proven disjoint: no write may enter an existing subtree or replace an existing file.
 * A live cache may be nonempty: only directory identity (not unrelated activity) matters there. */
internal fun probeDirectSpaceBudget(
    directory: File, allowMissing: Boolean = true, requireEmpty: Boolean = true,
    probe: SpaceProbe = AndroidSpaceProbe, contents: NormalArchiveContents? = null,
    bindContents: Boolean = requireEmpty
): DirectSpaceBudget? = try {
    fun capture(): Pair<File, DirectSpaceIdentity> {
        require(directory.isAbsolute && directory == directory.canonicalFile)
        val parent = directory.parentFile ?: directory
        val ps = requireNotNull(probe.stamp(parent))
        require(ps.directory && ps.inode != 0L)
        val leaf = probe.stamp(directory)
        val selected = if (leaf == null) {
            require(allowMissing && portableOutputLeaf(directory.name))
            parent
        } else {
            require(leaf.directory && leaf.inode != 0L)
            directory
        }
        require(selected.canRead() && selected.canWrite() && selected.canExecute())
        val observed = leaf ?: ps
        return selected to DirectSpaceIdentity(directory.path, ps.device, ps.inode,
            observed.device, observed.inode, leaf == null, observed.takeIf { bindContents || requireEmpty || leaf == null })
    }
    val (selected, id) = capture()
    val budget = probe.budget(selected)
    if (requireEmpty || id.missingLeaf) {
        val leafKey = if (id.missingLeaf) portablePathKey(directory.name) else null
        Files.newDirectoryStream(selected.toPath()).use { names ->
            var count = 0
            for (entry in names) {
                val name = entry.fileName.toString()
                require(++count <= if (leafKey != null) 100_000 else 4096)
                if (leafKey != null) require(portablePathKey(name) != leafKey)
                else require(contents?.excludesExistingTopLevel(name) == true)
            }
        }
    }
    if (budget.available < 0L || budget.block <= 0L || capture().second != id) null
    else DirectSpaceBudget(id, budget.available, budget.block)
} catch (_: Exception) {
    null
}
