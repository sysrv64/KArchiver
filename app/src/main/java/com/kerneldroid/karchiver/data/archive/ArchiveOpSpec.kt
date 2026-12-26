package com.kerneldroid.karchiver.data.archive

import android.content.Context
import android.content.Intent
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.ArchiveOutputConflictException
import com.kerneldroid.karchiver.data.CompressFormat
import com.kerneldroid.karchiver.data.ConflictPolicy
import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.data.SplitVolumeConflictException
import com.kerneldroid.karchiver.data.TransferLengthException
import com.kerneldroid.karchiver.data.TransferSourceChangedException
import com.kerneldroid.karchiver.data.normalizeArchiveName
import com.kerneldroid.karchiver.data.lowspace.MoltMutationDenied
import java.io.File

enum class OpKind { COMPRESS, EXTRACT, COPY, MOVE }

sealed interface OpOutcome {
    data object Success : OpOutcome
    data class Failed(val message: String) : OpOutcome
    data object Cancelled : OpOutcome
}

internal class OpSpec(
    val taskId: Long,
    val kind: OpKind,
    val label: String,
    sources: List<File>,
    dest: File,
    val elevationMode: String,
    val format: CompressFormat = CompressFormat.ZIP,
    onlyNames: List<String>? = null,
    val level: Int = -1,
    val encryptHeader: Boolean = true,
    val splitSizeBytes: Long = 0L,
    val relaxLimits: Boolean = false,
    val policy: ConflictPolicy = ConflictPolicy.REPLACE,
    existingNames: Set<String>? = null
) {
    // The service runs in the UI process and is START_NOT_STICKY. Keep the same
    // one-process lifetime as TaskManager, without putting unbounded arrays
    // into the Android Binder transaction. Snapshot caller-owned collections.
    val sources = sources.map { it.absoluteFile }
    val dest = dest.absoluteFile
    val onlyNames = onlyNames?.toList()
    val existingNames = existingNames?.toSet()

    // Lexical, never filesystem I/O on the main thread. A coarse common source
    // scope can serialize unrelated jobs but never skips a nested path.
    private val sourceScope = commonScope(this.sources)
    private val writeScope = when {
        kind != OpKind.COMPRESS -> this.dest
        splitSizeBytes > 0L -> this.dest.parentFile ?: this.dest
        else -> File(this.dest.parentFile, normalizeArchiveName(this.dest.name, format))
    }.scopePath()

    fun conflictsWith(other: OpSpec): Boolean {
        if (overlaps(writeScope, other.writeScope) ||
            overlaps(writeScope, other.sourceScope) ||
            overlaps(sourceScope, other.writeScope)
        ) return true
        // Two readers may share inputs. Moving a source is also a write.
        return (kind == OpKind.MOVE || other.kind == OpKind.MOVE) &&
            overlaps(sourceScope, other.sourceScope)
    }
}

private fun File.scopePath(): String =
    if (path.contains("/.")) normalize().path else path

private fun within(path: String, root: String): Boolean =
    root == "/" || path.equals(root, ignoreCase = true) ||
        (path.length > root.length && path[root.length] == '/' && path.startsWith(root, ignoreCase = true))

private fun overlaps(a: String, b: String): Boolean = within(a, b) || within(b, a)

private fun commonScope(sources: List<File>): String {
    var scope = sources.firstOrNull()?.scopePath() ?: "/"
    for (file in sources) {
        val path = file.scopePath()
        while (!within(path, scope)) {
            scope = scope.substringBeforeLast('/').ifEmpty { "/" }
        }
        if (scope == "/") break
    }
    return scope
}

internal fun buildServiceStartIntent(context: Context, taskId: Long): Intent =
    Intent(context, ArchiveService::class.java).apply {
        action = ArchiveService.ACTION_START
        putExtra(ArchiveService.EXTRA_TASK_ID, taskId)
    }

/**
 * A foreground launch may be denied after startForegroundService returned.
 * Complete the one request we consumed, never a duplicate or a live sibling.
 */
internal inline fun acceptForegroundStart(
    id: Long,
    failure: String,
    promote: () -> Unit
): OpSpec? {
    val spec = TaskManager.takeStart(id)
    val ready = try {
        promote()
        true
    } catch (_: RuntimeException) {
        false
    }
    if (spec == null || !TaskManager.isActive(id)) return null
    val cancelled = TaskManager.isCancelled(id)
    if (ready && !cancelled) return spec
    PasswordVault.wipe(id)
    if (cancelled) TaskManager.markFinished(id, TaskStatus.CANCELLED)
    else TaskManager.markFinished(id, TaskStatus.FAILED, failure)
    return null
}

private val cancelledCode = Regex("""(?i)(?:^|\s)code\s*=\s*${RustBridge.CODE_CANCELLED}(?:$|[\s;,:)])""")
private val cancelledMessage = Regex("""(?i)(?:(?:operation|task) (?:was )?)?cancell?ed[.!]?""")

internal fun isArchiveCancellationMessage(raw: String): Boolean =
    cancelledCode.containsMatchIn(raw) || cancelledMessage.matches(raw.trim())

internal fun moltMutationMessageRes(error: MoltMutationDenied): Int =
    if (error.recoveryPending) R.string.low_space_zip_mutation_blocked
    else R.string.low_space_zip_mutation_active

internal fun operationFailureLabel(error: Throwable): Int? = when (error) {
    is MoltMutationDenied -> moltMutationMessageRes(error)
    is java.nio.file.FileAlreadyExistsException -> R.string.browser_batch_rename_conflict_exists
    is ArchiveOutputConflictException -> R.string.archive_output_is_input
    is SplitVolumeConflictException -> R.string.archive_split_conflict
    is TransferLengthException -> R.string.archive_copy_size_changed
    is TransferSourceChangedException -> R.string.archive_copy_source_changed
    else -> null
}

internal fun mapOpFailure(context: Context, error: Throwable): OpOutcome =
    operationFailureLabel(error)?.let { OpOutcome.Failed(context.getString(it)) }
        ?: mapOpFailure(context, error.message)

internal fun mapOpFailure(context: Context, message: String?): OpOutcome {
    val raw = message ?: ""
    if (isArchiveCancellationMessage(raw)) {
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
