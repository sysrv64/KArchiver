package com.kerneldroid.karchiver.presentation.browser

import android.os.Environment
import androidx.annotation.StringRes
import com.kerneldroid.karchiver.R
import kotlinx.coroutines.CancellationException
import com.kerneldroid.karchiver.data.archive.isArchiveCancellationMessage
import com.kerneldroid.karchiver.data.archive.ArchivePassword
import com.kerneldroid.karchiver.data.isolation.ArchiveInspectionStatus
import com.kerneldroid.karchiver.data.isolation.IsolatedInspectionException
import com.kerneldroid.karchiver.data.DirectoryAccessIssue
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.PreviewListing
import com.kerneldroid.karchiver.data.SortBy
import com.kerneldroid.karchiver.data.TestReport
import com.kerneldroid.karchiver.data.TypeFilter
import java.io.File

enum class ViewMode { LIST, GRID }

data class SearchSettings(
    val searchInContent: Boolean = false,
    val searchInArchives: Boolean = true,
    val caseSensitive: Boolean = false,
    val maxScanMb: Int = 5
)

data class ArchivePreviewUiState(
    val file: File? = null,
    val isLoading: Boolean = false,
    val listing: PreviewListing? = null,
    @StringRes val error: Int? = null,
    val passwordUsed: ArchivePassword? = null,
    val securityNotice: String? = null,
    val sessionId: Int = 0
)

data class VerifyUiState(
    val file: File? = null,
    val isLoading: Boolean = false,
    val report: TestReport? = null,
    @StringRes val error: Int? = null,
    val attempt: Int = 0
)

sealed interface ConflictRequest {
    val destDir: File
    val existingNames: Set<String>
    val names: List<String>

    data class Paste(
        val files: List<File>,
        val move: Boolean,
        override val destDir: File,
        override val existingNames: Set<String>,
        override val names: List<String>,
        val clipboardVersion: Long,
        val elevationMode: String
    ) : ConflictRequest

    data class Extract(
        val archive: File,
        val password: ArchivePassword?,
        val topLevel: List<String>,
        override val destDir: File,
        override val existingNames: Set<String>,
        override val names: List<String>,
        val relaxLimits: Boolean = false,
        val wouldReplaceSource: Boolean = false
    ) : ConflictRequest
}

data class FolderSizeState(
    val path: String = "",
    val bytes: Long? = null,
    val isCalculating: Boolean = false,
    val skipped: Int = 0,
    val limited: Boolean = false,
    val lastMeasuredBytes: Long? = null
)

data class BrowserUiState(
    val currentDir: File = Environment.getExternalStorageDirectory(),
    val items: List<FileItem> = emptyList(),
    val selected: Set<String> = emptySet(),
    val sortBy: SortBy = SortBy.NAME,
    val typeFilter: TypeFilter = TypeFilter.ALL,
    val quickFilter: com.kerneldroid.karchiver.data.BrowserQuickFilter? = null,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val opRevision: Long = 0L,
    val ascending: Boolean = true,
    val viewMode: ViewMode = ViewMode.LIST,
    val query: String = "",
    val favorites: Set<String> = emptySet(),
    val hideHidden: Boolean = false,
    val foldersFirst: Boolean = true,
    val trashEnabled: Boolean = false,
    val systemBrowsing: Boolean = false,
    val elevationMode: String = "off",
    val isLoading: Boolean = false,
    val isSelectionMode: Boolean = false,
    val searchDeep: Boolean = false,
    val searchScanned: Int = 0,
    val searchCapped: Boolean = false,
    val accessIssue: DirectoryAccessIssue? = null,
    val searchSkippedEncrypted: Int = 0,
    val searchSkippedLimited: Int = 0,
    val fileReveal: BrowserFileReveal? = null,
    val searchPhase: com.kerneldroid.karchiver.data.search.DeepSearchPhase? = null,
    val searchStopped: Boolean = false,
    val searchFailed: Boolean = false,
    // Monotonic completion time, persisted only in the pane snapshot (not saved to disk).
    val searchCompletedAtMillis: Long? = null,
    // Render ownership changes only on an explicit pane switch; never publish a
    // directory under a different physical pane while the two StateFlows update.
    internal val paneEpoch: Long = 0L
)

@StringRes
internal fun previewArchiveError(e: Throwable): Int {
    if (e is IsolatedInspectionException) return isolatedPreviewError(e.status)
    val msg = e.message ?: ""
    return when {
        msg.contains("0x3F", ignoreCase = true) ||
            msg.contains("disabled key derivation", ignoreCase = true) -> R.string.archive_kdf_disabled_rejected
        msg.contains("wrong password", ignoreCase = true) -> R.string.browser_wrong_password
        msg.contains("password required", ignoreCase = true) -> R.string.browser_password_required
        e is CancellationException || isArchiveCancellationMessage(msg) -> R.string.browser_cancelled
        isArchiveAccessDenied(e) -> R.string.archive_access_unavailable
        msg.contains("unsupported", ignoreCase = true) -> R.string.browser_preview_unsupported
        else -> R.string.browser_could_not_read_archive
    }
}


@StringRes
internal fun isolatedPreviewError(status: ArchiveInspectionStatus): Int = when (status) {
    ArchiveInspectionStatus.INVALID -> R.string.browser_isolation_invalid
    ArchiveInspectionStatus.PASSWORD_REQUIRED -> R.string.browser_password_required
    ArchiveInspectionStatus.WRONG_PASSWORD -> R.string.browser_wrong_password
    ArchiveInspectionStatus.LIMIT -> R.string.browser_isolation_limit
    ArchiveInspectionStatus.UNSUPPORTED -> R.string.browser_isolation_unsupported
    ArchiveInspectionStatus.FAILED -> R.string.browser_isolation_failed
    ArchiveInspectionStatus.CANCELLED -> R.string.browser_cancelled
    ArchiveInspectionStatus.BUSY -> R.string.browser_isolation_busy
    ArchiveInspectionStatus.TIMEOUT -> R.string.browser_isolation_timeout
    ArchiveInspectionStatus.UNAVAILABLE -> R.string.browser_isolation_unavailable
    ArchiveInspectionStatus.INTERRUPTED -> R.string.browser_isolation_interrupted
}

/** An explicit retry repeats the same authorized isolated route. */
internal fun canRetryIsolatedPreview(@StringRes error: Int?): Boolean = when (error) {
    R.string.browser_isolation_busy,
    R.string.browser_isolation_timeout,
    R.string.browser_isolation_unavailable,
    R.string.browser_isolation_interrupted,
    R.string.browser_isolation_failed -> true
    else -> false
}
