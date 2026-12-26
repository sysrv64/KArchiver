// SPDX-License-Identifier: GPL-3.0-only
package com.kerneldroid.karchiver.data.elevation

import android.content.Context
import android.os.Environment
import android.os.storage.StorageManager
import android.system.Os
import com.kerneldroid.karchiver.data.lowspace.NormalArchiveContents
import com.kerneldroid.karchiver.data.space.probeDirectSpaceBudget
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class OrdinarySpaceRow(
    val directory: File?,
    val actor: String?,
    val availableBytes: Long?,
    val requiredBytes: Long?,
    val identity: Any?
)

internal data class OrdinarySpaceQuote(val destination: OrdinarySpaceRow, val staging: OrdinarySpaceRow?,
    val sharedUpperBound: Boolean = false)

private data class Store(val row: OrdinarySpaceRow, val unit: Long, val device: Long, val fresh: Boolean)

/**
 * These are observations of the ordinary extraction path. No source-space credit, and
 * never substitute the app's view when an authorized remote destination cannot be probed.
 * A protected target requires the entire app-side staging tree; an unreadable source
 * can require one compressed input copy even when a read descriptor usually succeeds.
 */
internal suspend fun inspectOrdinarySpaceBudgets(
    destination: File, stagingDirectory: File?, elevationMode: String,
    elevatedDestination: Boolean, stagedSource: Boolean, contents: NormalArchiveContents?, context: Context? = null
): OrdinarySpaceQuote = withContext(Dispatchers.IO) {
    fun unknown(path: File?) = OrdinarySpaceRow(path, null, null, null, null)
    fun direct(dir: File, target: Boolean): Store? {
        // Bind even a capacity-only target observation to its contents stamp. Thus a
        // newly admitted disjoint nonempty target can be compared with the pre-scan view.
        val checked = if (target && contents != null)
            probeDirectSpaceBudget(dir, allowMissing = true, requireEmpty = true, contents = contents) else null
        val b = checked ?: probeDirectSpaceBudget(dir, allowMissing = target, requireEmpty = false, bindContents = target)
        return b?.let { Store(OrdinarySpaceRow(dir, "app", it.availableBytes, null, it.identity to it.allocationUnit),
            it.allocationUnit, it.device, !target || checked != null) }
    }
    val output = if (elevatedDestination) {
        probeElevatedSpace(destination, elevationMode)?.let { b ->
            Store(OrdinarySpaceRow(destination, b.actor, b.availableBytes, null, b.identity),
                b.allocationUnit, b.device, b.identity.freshTarget)
        }
    } else direct(destination, true)
    val needsStaging = elevatedDestination || stagedSource
    val stage = if (needsStaging && stagingDirectory != null) direct(stagingDirectory, false) else null
    // Different st_dev across actors/FUSE is NOT proof of independent capacity. The
    // same upper bound must fit in both views. Never sum two available byte counts.
    val distinct = needsStaging && context != null && output != null && stage != null && stagingDirectory != null &&
        independentRemovableDestination(context, destination, output.device, stagingDirectory, stage.device)
    val (outputNeed, stageNeed) = ordinaryRequiredPair(contents, output?.unit, stage?.unit,
        output?.fresh == true, elevatedDestination, stagedSource, distinct)
    OrdinarySpaceQuote(
        output?.row?.copy(requiredBytes = outputNeed) ?: unknown(destination),
        if (needsStaging) stage?.row?.copy(requiredBytes = stageNeed) ?: unknown(stagingDirectory) else null,
        sharedUpperBound = needsStaging && !distinct
    )
}

internal fun ordinaryRequiredPair(
    contents: NormalArchiveContents?, outputUnit: Long?, stageUnit: Long?, fresh: Boolean,
    stagedOutput: Boolean, stagedSource: Boolean, provenDistinct: Boolean
): Pair<Long?, Long?> {
    val staged = stagedOutput || stagedSource
    if (contents == null || outputUnit == null || !fresh || (staged && stageUnit == null)) return null to null
    if (!staged) return contents.requiredBytes(outputUnit) to null
    if (provenDistinct) {
        val output = contents.requiredBytes(outputUnit) ?: return null to null
        val stage = contents.requiredBytes(checkNotNull(stageUnit), treeCopies = if (stagedOutput) 1 else 0,
            sourceCopy = stagedSource) ?: return null to null
        return output to stage
    }
    val both = contents.requiredBytes(maxOf(outputUnit, checkNotNull(stageUnit)),
        treeCopies = if (stagedOutput) 2 else 1, sourceCopy = stagedSource)
    return both to both
}

/** Prove one narrow distinct case: registered removable non-emulated storage versus the
 * default internal app data filesystem. A pair of different stat device IDs is not enough. */
private fun independentRemovableDestination(
    context: Context, out: File, outDev: Long, cache: File, cacheDev: Long
): Boolean = try {
    val manager = context.getSystemService(StorageManager::class.java)
    val volume = manager?.getStorageVolume(out)
    val data = context.dataDir.canonicalFile
    val storageRoot = volume?.uuid?.let { File("/storage", it) }
    manager != null && volume != null && volume.isRemovable && !volume.isEmulated &&
        volume.state == Environment.MEDIA_MOUNTED && storageRoot != null && storageRoot == storageRoot.canonicalFile &&
        manager.getStorageVolume(storageRoot) == volume && out.toPath().startsWith(storageRoot.toPath()) &&
        cache.canonicalFile.toPath().startsWith(data.toPath()) &&
        manager.getUuidForPath(cache) == StorageManager.UUID_DEFAULT &&
        Os.stat(storageRoot.path).st_dev == outDev && Os.stat(data.path).st_dev == cacheDev && outDev != cacheDev
} catch (_: Exception) { false }
