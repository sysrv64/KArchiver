@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalFoundationApi::class
)

package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.Icon

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.DirectoryAccessReason
import com.kerneldroid.karchiver.data.DirectoryAccessIssue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import com.kerneldroid.karchiver.presentation.components.EmptyStateView
import com.kerneldroid.karchiver.presentation.components.SearchOffVector

@Composable
internal fun EmptyState(
    query: String,
    modifier: Modifier = Modifier,
    filtered: Boolean = false
) {
    if (query.isNotBlank() || filtered) {
        EmptyStateView(
            imageVector = SearchOffVector,
            title = stringResource(R.string.browser_nothing_found),
            modifier = modifier
        )
    } else {
        EmptyStateView(
            symbol = AppSymbols.FolderOpen,
            title = stringResource(R.string.empty_folder),
            filled = true,
            modifier = modifier
        )
    }
}

private fun accessIssueTitleRes(issue: DirectoryAccessIssue): Int = when (issue.reason) {
    DirectoryAccessReason.DIRECTORY_NOT_FOUND -> R.string.browser_access_not_found_title
    DirectoryAccessReason.NOT_A_DIRECTORY -> R.string.browser_access_not_dir_title
    DirectoryAccessReason.IO_ERROR -> R.string.browser_access_io_error_title
    else -> R.string.browser_access_blocked_title
}

private fun isMissingOrIoIssue(issue: DirectoryAccessIssue): Boolean =
    issue.reason == DirectoryAccessReason.DIRECTORY_NOT_FOUND ||
        issue.reason == DirectoryAccessReason.NOT_A_DIRECTORY ||
        issue.reason == DirectoryAccessReason.IO_ERROR

@Composable
private fun accessIssueReasonText(issue: DirectoryAccessIssue): String {
    val backend = issue.backendName ?: stringResource(R.string.browser_access_backend_fallback)
    return when (issue.reason) {
        DirectoryAccessReason.ANDROID_DATA_SCOPED_STORAGE ->
            stringResource(R.string.browser_access_reason_scoped_storage)
        DirectoryAccessReason.ELEVATED_SCOPE_DISABLED ->
            stringResource(R.string.browser_access_reason_scope_disabled, backend)
        DirectoryAccessReason.SHIZUKU_SELINUX_APP_PRIVATE ->
            stringResource(R.string.browser_access_reason_selinux_app_private, backend)
        DirectoryAccessReason.MISSING_ALL_FILES_PERMISSION ->
            stringResource(R.string.browser_access_reason_all_files_permission)
        DirectoryAccessReason.ELEVATED_REQUIRED_SYSTEM ->
            stringResource(R.string.browser_access_reason_system_protected)
        DirectoryAccessReason.ELEVATED_BACKEND_UNAVAILABLE ->
            stringResource(R.string.browser_access_reason_backend_unavailable, backend)
        DirectoryAccessReason.POSIX_PERMISSION_DENIED ->
            stringResource(R.string.browser_access_reason_posix_denied)
        DirectoryAccessReason.DIRECTORY_NOT_FOUND ->
            stringResource(R.string.browser_access_reason_not_found)
        DirectoryAccessReason.NOT_A_DIRECTORY ->
            stringResource(R.string.browser_access_reason_not_dir)
        DirectoryAccessReason.IO_ERROR ->
            stringResource(R.string.browser_access_reason_io_error)
    }
}

internal val LocalOpenElevation = androidx.compose.runtime.staticCompositionLocalOf<(String) -> Unit> { {} }

@Composable
private fun ElevationAction(issue: DirectoryAccessIssue) {
    val key = issue.highlightKey ?: return
    val open = LocalOpenElevation.current
    androidx.compose.material3.Button(onClick = { open(key) }) {
        Text(stringResource(R.string.browser_open_elevation))
    }
}

@Composable
internal fun AccessIssueBanner(
    issue: DirectoryAccessIssue,
    modifier: Modifier = Modifier
) {
    val isMissingOrIo = isMissingOrIoIssue(issue)
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (isMissingOrIo) {
                    MaterialTheme.colorScheme.surfaceContainerHighest
                } else {
                    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f)
                },
                modifier = Modifier.size(40.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (isMissingOrIo) AppSymbols.ErrorOutline else AppSymbols.Lock,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = if (isMissingOrIo) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.onErrorContainer
                        }
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = stringResource(accessIssueTitleRes(issue)),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = accessIssueReasonText(issue),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                ElevationAction(issue)
            }
        }
    }
}

@Composable
internal fun AccessBlockedState(
    issue: DirectoryAccessIssue,
    modifier: Modifier = Modifier,
    inlineInList: Boolean = false,
    groupedWithParent: Boolean = false
) {
    val titleRes = accessIssueTitleRes(issue)
    val reasonText = accessIssueReasonText(issue)
    val isMissingOrIo = isMissingOrIoIssue(issue)
    val cardShape = if (groupedWithParent) {
        ListItemDefaults.segmentedShapes(index = 1, count = 2).shape
    } else {
        ListItemDefaults.segmentedShapes(index = 0, count = 1).shape
    }
    val outerModifier = if (inlineInList) modifier else modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 12.dp)
    Box(outerModifier, contentAlignment = if (inlineInList) Alignment.TopCenter else Alignment.Center) {
        Surface(
            shape = cardShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 248.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = if (isMissingOrIo) {
                        MaterialTheme.colorScheme.surfaceContainerHighest
                    } else {
                        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f)
                    },
                    modifier = Modifier.size(52.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (isMissingOrIo) AppSymbols.ErrorOutline else AppSymbols.Lock,
                            contentDescription = null,
                            modifier = Modifier.size(26.dp),
                            tint = if (isMissingOrIo) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.onErrorContainer
                            }
                        )
                    }
                }
                Text(
                    text = stringResource(titleRes),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = reasonText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                ElevationAction(issue)
                val detail = issue.detail?.takeIf { it.isNotBlank() }
                if (detail != null) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest
                    ) {
                        Text(
                            text = detail,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                }
            }
        }
    }
}
