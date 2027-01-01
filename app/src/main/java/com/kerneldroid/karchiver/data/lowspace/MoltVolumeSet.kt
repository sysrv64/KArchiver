package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.bestEffort
import java.io.File

/** Distinct, authenticated raw and disk-relative source vectors. */
internal enum class MoltVolumeProfile { DOTTED_RAW, CLASSIC_ZIP }

internal data class MoltVolumeIdentity(
    val profile: MoltVolumeProfile,
    val device: Long,
    val inodes: List<Long>,
    val explicitBindings: List<MoltSplitArchiveAccess.VolumeBinding>? = null,
) {
    val devices: Set<Long> get() = explicitBindings?.mapTo(linkedSetOf()) { it.fileId.device } ?: setOf(device)
    fun partIdentity(index: Int): String =
        explicitBindings?.get(index)?.fileId?.toString() ?: "$device:${inodes[index]}"

    private val encodedIdentity: String get() = when (profile) {
        MoltVolumeProfile.DOTTED_RAW ->
            MoltSplitArchiveAccess.SplitIdentity(device, inodes, explicitBindings).toString()
        MoltVolumeProfile.CLASSIC_ZIP ->
            MoltClassicZipAccess.ClassicIdentity(device, inodes, explicitBindings).toString()
    }

    fun paths(anchor: File): List<File> = when (profile) {
        MoltVolumeProfile.DOTTED_RAW -> MoltSplitArchiveAccess.SplitIdentity(device, inodes, explicitBindings).let {
            if (!it.validFor(anchor)) refuseSource()
            it.files(anchor)
        }
        MoltVolumeProfile.CLASSIC_ZIP -> MoltClassicZipAccess.ClassicIdentity(device, inodes, explicitBindings).let {
            if (!it.validFor(anchor)) refuseSource()
            it.files(anchor)
        }
    }

    /** Reserve numeric names under every selected source directory, never
     * under any unselected directory. The exact mapped paths stay protected
     * even when their live file or parent has disappeared. */
    fun reservesPath(anchor: File, target: File): Boolean = when (profile) {
        MoltVolumeProfile.DOTTED_RAW -> MoltSplitArchiveAccess.SplitIdentity(device, inodes, explicitBindings).let {
            if (!it.validFor(anchor)) refuseSource()
            it.reserves(anchor, target)
        }
        MoltVolumeProfile.CLASSIC_ZIP -> MoltClassicZipAccess.ClassicIdentity(device, inodes, explicitBindings).let {
            if (!it.validFor(anchor)) refuseSource()
            it.reserves(anchor, target)
        }
    }

    /** The conventional ZIP view omits the four-byte physical span marker. */
    fun physicalSizeForLogicalArchive(logicalBytes: Long): Long =
        Math.addExact(logicalBytes, if (profile == MoltVolumeProfile.CLASSIC_ZIP) 4L else 0L)

    /** Snapshot every pinned descriptor's physical EOF before the user
     * confirms a fresh run. A later cut uses WAL lengths instead. */
    fun namedPhysicalLengths(anchor: File): List<Long> {
        val names = discover(anchor)
        val owned = ArrayList<LowSpaceArchiveAccess>(names.size)
        try {
            for ((index, name) in names.withIndex()) {
                owned += openDirectLowSpaceArchive(name, writable = false, expectedIdentity = partIdentity(index))
            }
            val lengths = owned.map { it.length }
            if (owned.any { !it.verifyNamedSource() } || discover(anchor) != names ||
                owned.map { it.length } != lengths) refuseSource()
            return lengths
        } finally {
            owned.asReversed().forEach { bestEffort { it.close() } }
        }
    }

    fun namedPhysicalSize(anchor: File): Long = when (profile) {
        MoltVolumeProfile.DOTTED_RAW -> MoltSplitArchiveAccess.namedSize(anchor, encodedIdentity)
        MoltVolumeProfile.CLASSIC_ZIP -> MoltClassicZipAccess.namedSize(anchor, encodedIdentity)
    }

    fun discover(anchor: File): List<File> = when (profile) {
        MoltVolumeProfile.DOTTED_RAW -> MoltSplitArchiveAccess.boundIdentity(anchor, encodedIdentity).files(anchor)
        MoltVolumeProfile.CLASSIC_ZIP -> MoltClassicZipAccess.boundIdentity(anchor, encodedIdentity).files(anchor)
    }
}

/** A non-anchor target is legal only for an explicitly mapped set. The WAL
 * binds the directory itself, not just a device where the same pathname
 * might later be mounted. Never infer a recovery device from a live path. */
internal fun mappedOutputRoot(sourceId: String?, encoded: String): DirectSourceIdentity? {
    if (encoded.length !in 3..41) return null
    val fields = encoded.split(':')
    if (fields.size != 2) return null
    val root = DirectSourceIdentity(fields[0].toLongOrNull() ?: return null, fields[1].toLongOrNull() ?: return null)
    if (root.toString() != encoded || root.inode == 0L) return null
    val group = sourceId?.let(::parseMoltVolumeIdentity) ?: return null
    return root.takeIf { it.device != group.device && group.explicitBindings?.any { part -> part.fileId.device == it.device } == true }
}

internal fun parseMoltVolumeIdentity(id: String): MoltVolumeIdentity? =
    MoltSplitArchiveAccess.parseIdentity(id)?.let {
        MoltVolumeIdentity(MoltVolumeProfile.DOTTED_RAW, it.device, it.inodes, it.explicit)
    } ?: MoltClassicZipAccess.parseIdentity(id)?.let {
        MoltVolumeIdentity(MoltVolumeProfile.CLASSIC_ZIP, it.device, it.inodes, it.explicit)
    }

/** Fresh classic ZIP requires a positive read-only EOCD probe. A recorded
 * recovery may have a torn EOCD, so its exact vector identity is decisive. */
internal fun directMoltNamedIdentity(archive: File, recordedIdentity: String?): String =
    directMoltNamedIdentity(archive, recordedIdentity, null)

internal fun directMoltNamedIdentity(
    archive: File, recordedIdentity: String?, explicitVolumePaths: List<File>?
): String = directMoltNamedIdentity(archive, recordedIdentity, explicitVolumePaths, null)

internal fun directMoltNamedIdentity(
    archive: File, recordedIdentity: String?, explicitVolumePaths: List<File>?,
    onClassicCandidate: (() -> Unit)?,
): String = when {
    MoltSplitArchiveAccess.isFirst(archive.name) ->
        MoltSplitArchiveAccess.boundIdentity(archive, recordedIdentity, explicitVolumePaths).toString()
    recordedIdentity?.let(MoltClassicZipAccess::isClassicIdentity) == true ||
        (MoltClassicZipAccess.isFinal(archive.name) &&
            (explicitVolumePaths != null || MoltClassicZipAccess.candidate(archive))) -> {
        // The final EOCD may identify a split even when the data parts are elsewhere.
        // Report the hint before binding: never use it as authority to open or mutate.
        onClassicCandidate?.invoke()
        MoltClassicZipAccess.boundIdentity(archive, recordedIdentity, explicitVolumePaths).toString()
    }
    explicitVolumePaths != null -> throw LowSpaceException(LowSpaceFailure.MULTI_VOLUME, "Unsupported explicit volume map anchor")
    else -> directNamedIdentity(archive).toString()
}
