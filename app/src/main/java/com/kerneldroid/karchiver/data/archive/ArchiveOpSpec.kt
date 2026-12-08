package com.kerneldroid.karchiver.data.archive

import android.content.Context
import android.content.Intent
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.CompressFormat
import com.kerneldroid.karchiver.data.ConflictPolicy
import java.io.File

enum class OpKind { COMPRESS, EXTRACT, COPY, MOVE }

sealed interface OpOutcome {
    data object Success : OpOutcome
    data class Failed(val message: String) : OpOutcome
    data object Cancelled : OpOutcome
}

internal data class OpSpec(
    val taskId: Long,
    val kind: OpKind,
    val label: String,
    val srcPaths: List<String>?,
    val archivePath: String?,
    val destPath: String,
    val formatName: String?,
    val elevationMode: String,
    val onlyNames: List<String>?,
    val level: Int = -1,
    val encryptHeader: Boolean = true,
    val splitSizeBytes: Long = 0L,
    val relaxLimits: Boolean = false,
    val policyName: String? = null,
    val existingNames: List<String>? = null
)

internal fun buildExtractIntent(
    context: Context,
    taskId: Long,
    archive: File,
    destDir: File,
    elevationMode: String,
    onlyNames: List<String>?,
    relaxLimits: Boolean
): Intent = Intent(context, ArchiveService::class.java).apply {
    action = ArchiveService.ACTION_START
    putExtra(ArchiveService.EXTRA_TASK_ID, taskId)
    putExtra(ArchiveService.EXTRA_KIND, OpKind.EXTRACT.name)
    putExtra(ArchiveService.EXTRA_LABEL, archive.name)
    putExtra(ArchiveService.EXTRA_ARCHIVE, archive.absolutePath)
    putExtra(ArchiveService.EXTRA_DEST, destDir.absolutePath)
    putExtra(ArchiveService.EXTRA_ELEVATION, elevationMode)
    if (onlyNames != null) putExtra(ArchiveService.EXTRA_ONLY_NAMES, onlyNames.toTypedArray())
    if (relaxLimits) putExtra(ArchiveService.EXTRA_RELAX_LIMITS, true)
}

internal fun buildCompressIntent(
    context: Context,
    taskId: Long,
    sources: List<File>,
    dest: File,
    format: CompressFormat,
    elevationMode: String,
    level: Int,
    encryptHeader: Boolean,
    splitSizeBytes: Long
): Intent = Intent(context, ArchiveService::class.java).apply {
    action = ArchiveService.ACTION_START
    putExtra(ArchiveService.EXTRA_TASK_ID, taskId)
    putExtra(ArchiveService.EXTRA_KIND, OpKind.COMPRESS.name)
    putExtra(ArchiveService.EXTRA_LABEL, dest.name)
    putExtra(ArchiveService.EXTRA_SOURCES, sources.map { it.absolutePath }.toTypedArray())
    putExtra(ArchiveService.EXTRA_DEST, dest.absolutePath)
    putExtra(ArchiveService.EXTRA_FORMAT, format.name)
    putExtra(ArchiveService.EXTRA_ELEVATION, elevationMode)
    putExtra(ArchiveService.EXTRA_LEVEL, level)
    putExtra(ArchiveService.EXTRA_ENCRYPT_HEADER, encryptHeader)
    if (splitSizeBytes > 0L) putExtra(ArchiveService.EXTRA_SPLIT_SIZE_BYTES, splitSizeBytes)
}

internal fun buildPasteIntent(
    context: Context,
    taskId: Long,
    sources: List<File>,
    destDir: File,
    move: Boolean,
    policy: ConflictPolicy,
    existingNames: Set<String>,
    elevationMode: String,
    label: String?
): Intent = Intent(context, ArchiveService::class.java).apply {
    action = ArchiveService.ACTION_START
    putExtra(ArchiveService.EXTRA_TASK_ID, taskId)
    putExtra(ArchiveService.EXTRA_KIND, if (move) OpKind.MOVE.name else OpKind.COPY.name)
    putExtra(ArchiveService.EXTRA_LABEL, label ?: sources.firstOrNull()?.name ?: destDir.name)
    putExtra(ArchiveService.EXTRA_SOURCES, sources.map { it.absolutePath }.toTypedArray())
    putExtra(ArchiveService.EXTRA_DEST, destDir.absolutePath)
    putExtra(ArchiveService.EXTRA_POLICY, policy.name)
    putExtra(ArchiveService.EXTRA_EXISTING_NAMES, existingNames.toTypedArray())
    putExtra(ArchiveService.EXTRA_ELEVATION, elevationMode)
}

internal fun parseArchiveOpSpec(intent: Intent): OpSpec? {
    val taskId = intent.getLongExtra(ArchiveService.EXTRA_TASK_ID, 0L)
    if (taskId <= 0L) return null
    val kindName = intent.getStringExtra(ArchiveService.EXTRA_KIND) ?: return null
    val kind = try {
        OpKind.valueOf(kindName)
    } catch (_: Exception) {
        return null
    }
    val label = intent.getStringExtra(ArchiveService.EXTRA_LABEL) ?: ""
    val elevationMode = intent.getStringExtra(ArchiveService.EXTRA_ELEVATION) ?: "off"
    val dest = intent.getStringExtra(ArchiveService.EXTRA_DEST) ?: return null
    return when (kind) {
        OpKind.COMPRESS -> {
            val src = intent.getStringArrayExtra(ArchiveService.EXTRA_SOURCES)?.toList()
            val formatName = intent.getStringExtra(ArchiveService.EXTRA_FORMAT)
            if (src.isNullOrEmpty() || formatName.isNullOrEmpty()) return null
            OpSpec(
                taskId = taskId,
                kind = kind,
                label = label,
                srcPaths = src,
                archivePath = null,
                destPath = dest,
                formatName = formatName,
                elevationMode = elevationMode,
                onlyNames = null,
                level = intent.getIntExtra(ArchiveService.EXTRA_LEVEL, -1),
                encryptHeader = intent.getBooleanExtra(ArchiveService.EXTRA_ENCRYPT_HEADER, true),
                splitSizeBytes = intent.getLongExtra(ArchiveService.EXTRA_SPLIT_SIZE_BYTES, 0L)
            )
        }
        OpKind.EXTRACT -> {
            val archive = intent.getStringExtra(ArchiveService.EXTRA_ARCHIVE) ?: return null
            val onlyNames = intent.getStringArrayExtra(ArchiveService.EXTRA_ONLY_NAMES)?.toList()
            OpSpec(
                taskId = taskId,
                kind = kind,
                label = label,
                srcPaths = null,
                archivePath = archive,
                destPath = dest,
                formatName = null,
                elevationMode = elevationMode,
                onlyNames = onlyNames,
                relaxLimits = intent.getBooleanExtra(ArchiveService.EXTRA_RELAX_LIMITS, false)
            )
        }
        OpKind.COPY, OpKind.MOVE -> {
            val src = intent.getStringArrayExtra(ArchiveService.EXTRA_SOURCES)?.toList()
            if (src.isNullOrEmpty()) return null
            val policyName = intent.getStringExtra(ArchiveService.EXTRA_POLICY)
            val existingNames = intent.getStringArrayExtra(ArchiveService.EXTRA_EXISTING_NAMES)?.toList()
            OpSpec(
                taskId = taskId,
                kind = kind,
                label = label,
                srcPaths = src,
                archivePath = null,
                destPath = dest,
                formatName = null,
                elevationMode = elevationMode,
                onlyNames = null,
                policyName = policyName,
                existingNames = existingNames
            )
        }
    }
}

internal fun mapOpFailure(context: Context, message: String?): OpOutcome {
    val raw = message ?: ""
    if (raw.contains("ancell", ignoreCase = true) || raw.contains("code=2")) {
        return OpOutcome.Cancelled
    }
    var out = raw.trim().replace('\n', ' ').replace('\r', ' ')
    while (out.contains("  ")) {
        out = out.replace("  ", " ")
    }
    if (out.isBlank()) {
        out = context.getString(R.string.archive_operation_failed)
    }
    if (out.length > 200) {
        out = out.substring(0, 200)
    }
    return OpOutcome.Failed(out)
}
