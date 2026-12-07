@file:OptIn(ExperimentalMaterial3Api::class)

package com.kerneldroid.karchiver.presentation.browser

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.BatchRenameCaseMode
import com.kerneldroid.karchiver.data.BatchRenameConfig
import com.kerneldroid.karchiver.data.BatchRenameConflict
import com.kerneldroid.karchiver.data.BatchRenameItem
import com.kerneldroid.karchiver.data.BatchRenamer
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.Icon

@Composable
internal fun BatchRenameDialog(
    items: List<FileItem>,
    existingNames: Set<String>,
    onApply: (List<BatchRenameItem>) -> Unit,
    onDismiss: () -> Unit
) {
    var template by remember { mutableStateOf("") }
    var find by remember { mutableStateOf("") }
    var replace by remember { mutableStateOf("") }
    var useRegex by remember { mutableStateOf(false) }
    var caseSensitive by remember { mutableStateOf(true) }
    var prefix by remember { mutableStateOf("") }
    var suffix by remember { mutableStateOf("") }
    var caseMode by remember { mutableStateOf(BatchRenameCaseMode.UNCHANGED) }

    val config = remember(template, find, replace, useRegex, caseSensitive, prefix, suffix, caseMode) {
        BatchRenameConfig(
            template = template,
            find = find,
            replace = replace,
            useRegex = useRegex,
            caseSensitive = caseSensitive,
            prefix = prefix,
            suffix = suffix,
            caseMode = caseMode
        )
    }

    val preview = remember(items, config, existingNames) {
        BatchRenamer.previewWithValidation(items, config, existingNames)
    }
    val conflictCount = remember(preview) { preview.items.count { it.conflict != null } }
    val changedCount = remember(preview) { preview.items.count { it.hasChanged } }
    val canApply = preview.regexError == null && conflictCount == 0 && changedCount > 0

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(AppSymbols.Edit, null) },
        title = { Text(stringResource(R.string.browser_batch_rename_title, items.size)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = template,
                    onValueChange = { template = it },
                    label = { Text(stringResource(R.string.browser_batch_rename_template)) },
                    placeholder = { Text("{name}_{n:02}") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf("{name}", "{n:02}", "{date}").forEach { token ->
                        AssistChip(
                            onClick = { template += token },
                            label = { Text(token) }
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = find,
                        onValueChange = { find = it },
                        label = { Text(stringResource(R.string.browser_batch_rename_find)) },
                        singleLine = true,
                        isError = preview.regexError != null,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = replace,
                        onValueChange = { replace = it },
                        label = { Text(stringResource(R.string.browser_batch_rename_replace)) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f)
                    )
                }
                preview.regexError?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilterChip(
                        selected = useRegex,
                        onClick = { useRegex = !useRegex },
                        label = { Text(stringResource(R.string.browser_batch_rename_regex)) }
                    )
                    FilterChip(
                        selected = caseSensitive,
                        onClick = { caseSensitive = !caseSensitive },
                        label = { Text(stringResource(R.string.browser_batch_rename_case_sensitive)) }
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = prefix,
                        onValueChange = { prefix = it },
                        label = { Text(stringResource(R.string.browser_batch_rename_prefix)) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = suffix,
                        onValueChange = { suffix = it },
                        label = { Text(stringResource(R.string.browser_batch_rename_suffix)) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f)
                    )
                }
                val caseOptions = listOf(
                    BatchRenameCaseMode.UNCHANGED to R.string.browser_batch_rename_case_unchanged,
                    BatchRenameCaseMode.LOWER to R.string.browser_batch_rename_case_lower,
                    BatchRenameCaseMode.UPPER to R.string.browser_batch_rename_case_upper,
                    BatchRenameCaseMode.TITLE to R.string.browser_batch_rename_case_title
                )
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    caseOptions.forEachIndexed { index, (mode, labelRes) ->
                        SegmentedButton(
                            selected = caseMode == mode,
                            onClick = { caseMode = mode },
                            shape = SegmentedButtonDefaults.itemShape(index = index, count = caseOptions.size),
                            label = {
                                Text(
                                    stringResource(labelRes),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        )
                    }
                }
                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        stringResource(R.string.browser_batch_rename_preview),
                        style = MaterialTheme.typography.titleSmall
                    )
                    if (conflictCount > 0) {
                        Text(
                            stringResource(R.string.browser_batch_rename_conflicts, conflictCount),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 200.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(preview.items, key = { it.file.absolutePath }) { entry ->
                        val hasConflict = entry.conflict != null
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (hasConflict) MaterialTheme.colorScheme.errorContainer
                            else if (entry.hasChanged) MaterialTheme.colorScheme.surfaceContainerHigh
                            else MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                                Text(
                                    text = entry.originalName,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (hasConflict) MaterialTheme.colorScheme.onErrorContainer
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    if (hasConflict) {
                                        Icon(
                                            AppSymbols.Warning,
                                            null,
                                            modifier = Modifier.size(14.dp),
                                            tint = MaterialTheme.colorScheme.error
                                        )
                                    }
                                    Text(
                                        text = entry.newName.ifBlank { "—" },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (hasConflict) MaterialTheme.colorScheme.onErrorContainer
                                        else if (entry.hasChanged) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                entry.conflict?.let { conflict ->
                                    val conflictRes = when (conflict) {
                                        BatchRenameConflict.EMPTY -> R.string.browser_batch_rename_conflict_empty
                                        BatchRenameConflict.INVALID_CHARS -> R.string.browser_batch_rename_conflict_invalid
                                        BatchRenameConflict.DUPLICATE_TARGET -> R.string.browser_batch_rename_conflict_duplicate
                                        BatchRenameConflict.ALREADY_EXISTS -> R.string.browser_batch_rename_conflict_exists
                                    }
                                    Text(
                                        text = stringResource(conflictRes),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = canApply,
                onClick = { onApply(preview.items) }
            ) {
                Text(stringResource(R.string.browser_apply))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}
