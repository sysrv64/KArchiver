package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.data.isolation.ArchiveInspectionPolicy
import com.kerneldroid.karchiver.data.isolation.ArchiveInspectionStatus
import com.kerneldroid.karchiver.data.isolation.IsolatedInspectionException
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption

internal const val MAX_ISOLATED_HANDOFF_MEMBERS = 32
internal const val MAX_ISOLATED_HANDOFF_BYTES = 64L * 1024L * 1024L

internal data class IsolatedHandoffMember(
    val archiveName: String,
    val relativePath: String,
    val expectedSize: Long,
)

private fun handoffComponents(path: String): List<String> {
    val components = path.split('/')
    if (path.isEmpty() || '\u0000' in path || '\\' in path ||
        components.any { it.isEmpty() || it == "." || it == ".." } ||
        (components.first().length >= 2 && components.first()[0].isLetter() && components.first()[1] == ':')
    ) throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
    return components
}

internal fun validateIsolatedHandoffMembers(members: List<IsolatedHandoffMember>) {
    if (members.isEmpty() || members.size > MAX_ISOLATED_HANDOFF_MEMBERS) {
        throw IsolatedInspectionException(ArchiveInspectionStatus.LIMIT)
    }
    val paths = HashSet<String>(members.size)
    var remaining = MAX_ISOLATED_HANDOFF_BYTES
    for (member in members) {
        handoffComponents(member.relativePath)
        if (!paths.add(member.relativePath)) throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
        if (member.expectedSize < 0L ||
            member.expectedSize > minOf(remaining, ArchiveInspectionPolicy.MAX_RESULT_BYTES.toLong())
        ) throw IsolatedInspectionException(ArchiveInspectionStatus.LIMIT)
        remaining -= member.expectedSize
    }
    // A selected file cannot also be an ancestor of another selected file.
    for (path in paths) {
        var slash = path.indexOf('/')
        while (slash >= 0) {
            if (path.substring(0, slash) in paths) {
                throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
            }
            slash = path.indexOf('/', slash + 1)
        }
    }
}

/** Only used with a verified, private, previously empty share request.
 * Parent-owned path components, create-only publication, and no worker metadata. */
internal fun writeIsolatedHandoffMember(request: File, relativePath: String, bytes: ByteArray) {
    val parts = handoffComponents(relativePath)
    var parent = request.toPath()
    for (name in parts.dropLast(1)) {
        parent = parent.resolve(name)
        if (!Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(parent)
        if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
        }
    }
    Files.newOutputStream(
        parent.resolve(parts.last()), StandardOpenOption.CREATE_NEW,
        StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS
    ).use { it.write(bytes) }
}
