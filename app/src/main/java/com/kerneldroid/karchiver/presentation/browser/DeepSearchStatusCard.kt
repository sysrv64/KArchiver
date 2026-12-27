@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package com.kerneldroid.karchiver.presentation.browser

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.search.DeepSearchPhase

/** Remains reachable while scrolling results; counts are measured, not estimated percentages. */
@Composable
internal fun DeepSearchStatusCard(
    state: BrowserUiState,
    onPause: () -> Unit,
    onContinue: () -> Unit,
    onStop: () -> Unit,
    onRestart: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val phase = state.searchPhase
    val scanned = pluralStringResource(
        if (state.searchCapped) R.plurals.browser_scanned_files_limit else R.plurals.browser_scanned_files,
        state.searchScanned, state.searchScanned
    )
    val counts = if (state.searchSkippedEncrypted == 0 && state.searchSkippedLimited == 0) scanned
    else stringResource(R.string.browser_sift_progress_skipped, scanned, state.searchSkippedEncrypted, state.searchSkippedLimited)
    Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = stringResource(when {
                        phase == DeepSearchPhase.PAUSED -> R.string.browser_deep_search_paused
                        phase != null -> R.string.browser_deep_search_running
                        state.searchFailed -> R.string.browser_deep_search_failed
                        state.searchStopped -> R.string.browser_deep_search_stopped
                        else -> R.string.browser_deep_search_complete
                    }),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f)
                )
                if (phase != null) {
                    TextButton(onClick = if (phase == DeepSearchPhase.PAUSED) onContinue else onPause) {
                        Text(stringResource(if (phase == DeepSearchPhase.PAUSED) R.string.browser_deep_search_continue else R.string.browser_deep_search_pause))
                    }
                    TextButton(onClick = onStop) { Text(stringResource(R.string.browser_deep_search_stop)) }
                } else if (state.searchStopped || state.searchFailed) {
                    TextButton(onClick = onRestart) { Text(stringResource(R.string.browser_deep_search_restart)) }
                }
            }
            Text(counts, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (phase != null) {
                Spacer(Modifier.height(8.dp))
                if (phase == DeepSearchPhase.RUNNING) LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                else Spacer(Modifier.height(10.dp)) // Match the wavy indicator container.
            }
        }
    }
}
