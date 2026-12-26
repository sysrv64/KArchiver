package com.kerneldroid.karchiver.data.lowspace

import java.io.File

/** Distinct, authenticated raw and disk-relative source vectors. */
internal enum class MoltVolumeProfile { DOTTED_RAW, CLASSIC_ZIP }

internal data class MoltVolumeIdentity(
    val profile: MoltVolumeProfile,
    val device: Long,
    val inodes: List<Long>,
) {
    fun paths(anchor: File): List<File> = when (profile) {
        MoltVolumeProfile.DOTTED_RAW -> (1..inodes.size).map { MoltSplitArchiveAccess.partName(anchor, it) }
        MoltVolumeProfile.CLASSIC_ZIP -> inodes.indices.map { MoltClassicZipAccess.partName(anchor, it, inodes.size) }
    }

    /** The conventional ZIP view omits the four-byte physical span marker. */
    fun physicalSizeForLogicalArchive(logicalBytes: Long): Long =
        Math.addExact(logicalBytes, if (profile == MoltVolumeProfile.CLASSIC_ZIP) 4L else 0L)

    fun namedPhysicalSize(anchor: File): Long = when (profile) {
        MoltVolumeProfile.DOTTED_RAW -> MoltSplitArchiveAccess.namedSize(anchor)
        MoltVolumeProfile.CLASSIC_ZIP -> MoltClassicZipAccess.namedSize(anchor)
    }

    fun discover(anchor: File): List<File> = when (profile) {
        MoltVolumeProfile.DOTTED_RAW -> MoltSplitArchiveAccess.discover(anchor)
        MoltVolumeProfile.CLASSIC_ZIP -> MoltClassicZipAccess.discover(anchor)
    }
}

internal fun parseMoltVolumeIdentity(id: String): MoltVolumeIdentity? =
    MoltSplitArchiveAccess.parseIdentity(id)?.let {
        MoltVolumeIdentity(MoltVolumeProfile.DOTTED_RAW, it.device, it.inodes)
    } ?: MoltClassicZipAccess.parseIdentity(id)?.let {
        MoltVolumeIdentity(MoltVolumeProfile.CLASSIC_ZIP, it.device, it.inodes)
    }

/** Fresh classic ZIP requires a positive read-only EOCD probe. A recorded
 * recovery may have a torn EOCD, so its exact vector identity is decisive. */
internal fun directMoltNamedIdentity(archive: File, recordedIdentity: String?): String = when {
    MoltSplitArchiveAccess.isFirst(archive.name) -> MoltSplitArchiveAccess.namedIdentity(archive).toString()
    recordedIdentity?.let(MoltClassicZipAccess::isClassicIdentity) == true ||
        (MoltClassicZipAccess.isFinal(archive.name) && MoltClassicZipAccess.candidate(archive)) ->
        MoltClassicZipAccess.namedIdentity(archive).toString()
    else -> directNamedIdentity(archive).toString()
}
