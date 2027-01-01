@file:OptIn(ExperimentalMaterial3Api::class)

package com.kerneldroid.karchiver.presentation.browser

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.presentation.components.SmoothDialogHost
import com.kerneldroid.karchiver.presentation.components.dialogSizeSpring
import com.kerneldroid.karchiver.ui.theme.LocalMicroAnimationsEnabled
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.BatchRenameCaseMode
import com.kerneldroid.karchiver.data.BatchRenameConfig
import com.kerneldroid.karchiver.data.BatchRenameConflict
import com.kerneldroid.karchiver.data.BatchRenameItem
import com.kerneldroid.karchiver.data.BatchRenamer
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.Icon
import com.kerneldroid.karchiver.presentation.components.horizontalEdgeFade
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion

private enum class BatchRenameTab { PATTERN, REPLACE, FORMAT }

@Composable
internal fun BatchRenameDialog(
    items: List<FileItem>,
    existingNames: Set<String>,
    onApply: (List<BatchRenameItem>) -> Unit,
    onDismiss: () -> Unit
) {
    var activeTab by remember { mutableStateOf(BatchRenameTab.PATTERN) }
    var template by remember { mutableStateOf("") }
    var find by remember { mutableStateOf("") }
    var replace by remember { mutableStateOf("") }
    var useRegex by remember { mutableStateOf(false) }
    var caseSensitive by remember { mutableStateOf(true) }
    var prefix by remember { mutableStateOf("") }
    var suffix by remember { mutableStateOf("") }
    var caseMode by remember { mutableStateOf(BatchRenameCaseMode.UNCHANGED) }

    val hasAnyRule = template.isNotEmpty() || find.isNotEmpty() || replace.isNotEmpty() ||
        useRegex || !caseSensitive || prefix.isNotEmpty() || suffix.isNotEmpty() ||
        caseMode != BatchRenameCaseMode.UNCHANGED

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

    val motion = LocalMicroAnimationsEnabled.current && KArchiverMotion.enabled
    val density = LocalDensity.current
    val bodyLineDp = with(density) { MaterialTheme.typography.bodySmall.lineHeight.toDp() }
    val labelLineDp = with(density) { MaterialTheme.typography.labelSmall.lineHeight.toDp() }
    val singleRowDp = maxOf(bodyLineDp, 16.dp) + 12.dp + 1.dp
    val conflictRowDp = maxOf(bodyLineDp, 16.dp) + 2.dp + labelLineDp + 12.dp + 1.dp
    val previewMaxHeight = (if (conflictCount > 0) conflictRowDp else singleRowDp) * 3 + 8.dp

    SmoothDialogHost(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
            modifier = Modifier
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .testTag("batch-rename-dialog-card")
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Compact single-row header
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.browser_batch_rename_heading),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Text(
                            text = items.size.toString(),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    AnimatedVisibility(
                        visible = hasAnyRule,
                        enter = fadeIn(KArchiverMotion.fastFade),
                        exit = fadeOut(KArchiverMotion.fastFade)
                    ) {
                        TextButton(
                            onClick = {
                                template = ""
                                find = ""
                                replace = ""
                                useRegex = false
                                caseSensitive = true
                                prefix = ""
                                suffix = ""
                                caseMode = BatchRenameCaseMode.UNCHANGED
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.heightIn(min = 32.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.browser_batch_rename_reset),
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }
                }

                // The rule editor may scroll in a genuinely short window or
                // with the keyboard raised, while header and actions stay visible.
                Column(
                    modifier = Modifier.fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    val tabs = listOf(
                        BatchRenameTab.PATTERN to R.string.browser_batch_rename_tab_pattern,
                        BatchRenameTab.REPLACE to R.string.browser_batch_rename_tab_replace,
                        BatchRenameTab.FORMAT to R.string.browser_batch_rename_tab_format,
                    )
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        tabs.forEachIndexed { index, (tab, labelRes) ->
                            SegmentedButton(
                                selected = activeTab == tab,
                                onClick = { activeTab = tab },
                                shape = SegmentedButtonDefaults.itemShape(index = index, count = tabs.size),
                                icon = {},
                                label = {
                                    Text(
                                        text = stringResource(labelRes),
                                        style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                            )
                        }
                    }

                    // The outer body is the sole vertical scroll container. Rule pages
                    // measure their actual content; a short tab must not reserve a
                    // tall viewport, and a taller one must not hide its fields.
                    AnimatedContent(
                        targetState = activeTab,
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.TopStart,
                        transitionSpec = {
                            val content = if (motion) {
                                fadeIn(tween(150)) togetherWith fadeOut(tween(90))
                            } else {
                                EnterTransition.None togetherWith ExitTransition.None
                            }
                            if (motion) {
                                content using SizeTransform(clip = true) { _, _ -> dialogSizeSpring() }
                            } else {
                                content.using(null)
                            }
                        },
                        label = "batchRenameTab"
                    ) { tab ->
                        when (tab) {
                            BatchRenameTab.PATTERN -> {
                                Column(
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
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
                                    val tokenScroll = rememberScrollState()
                                    // Intentional design: single-line scrollable chip row with edge fade.
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalEdgeFade(tokenScroll)
                                            .horizontalScroll(tokenScroll),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        listOf("{name}", "{n:02}", "{date}").forEach { token ->
                                            AssistChip(
                                                onClick = { template += token },
                                                label = {
                                                    Text(
                                                        text = token,
                                                        style = MaterialTheme.typography.labelMedium
                                                    )
                                                }
                                            )
                                        }
                                    }
                                }
                            }

                            BatchRenameTab.REPLACE -> {
                                Column(
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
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
                                            color = MaterialTheme.colorScheme.error,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        FilterChip(
                                            shapes = FilterChipDefaults.shapes(),
                                            selected = useRegex,
                                            onClick = { useRegex = !useRegex },
                                            label = { Text(stringResource(R.string.browser_batch_rename_regex)) }
                                        )
                                        FilterChip(
                                            shapes = FilterChipDefaults.shapes(),
                                            selected = caseSensitive,
                                            onClick = { caseSensitive = !caseSensitive },
                                            label = { Text(stringResource(R.string.browser_batch_rename_case_sensitive)) }
                                        )
                                    }
                                }
                            }

                            BatchRenameTab.FORMAT -> {
                                Column(
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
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
                                                shape = SegmentedButtonDefaults.itemShape(
                                                    index = index,
                                                    count = caseOptions.size
                                                ),
                                                icon = {},
                                                label = {
                                                    Text(
                                                        text = stringResource(labelRes),
                                                        style = MaterialTheme.typography.labelMedium,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Preview stays outside the rule editor's verticalScroll so the
                // bounded 3-row LazyColumn scrolls independently up and down.
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 24.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.browser_batch_rename_preview),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (conflictCount > 0) {
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.errorContainer
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(
                                            AppSymbols.Warning,
                                            null,
                                            modifier = Modifier.size(12.dp),
                                            tint = MaterialTheme.colorScheme.onErrorContainer
                                        )
                                        Text(
                                            text = pluralStringResource(R.plurals.browser_batch_rename_conflicts, conflictCount, conflictCount),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onErrorContainer
                                        )
                                    }
                                }
                            } else {
                                Text(
                                    text = stringResource(
                                        R.string.browser_batch_rename_changed_count,
                                        changedCount,
                                        preview.items.size
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (changedCount > 0) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            LazyColumn(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = previewMaxHeight)
                                    .testTag("batch-rename-preview-list"),
                                contentPadding = PaddingValues(vertical = 4.dp)
                            ) {
                                itemsIndexed(
                                    items = preview.items,
                                    key = { _, it -> it.file.absolutePath }
                                ) { index, entry ->
                                    val hasConflict = entry.conflict != null
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .then(
                                                if (hasConflict) Modifier.background(
                                                    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
                                                ) else Modifier
                                            )
                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        when {
                                            hasConflict -> {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                    modifier = Modifier.fillMaxWidth()
                                                ) {
                                                    Icon(
                                                        AppSymbols.Warning,
                                                        null,
                                                        modifier = Modifier.size(14.dp),
                                                        tint = MaterialTheme.colorScheme.error
                                                    )
                                                    Text(
                                                        text = entry.originalName,
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f),
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                        modifier = Modifier.weight(1f, fill = false)
                                                    )
                                                    Icon(
                                                        imageVector = AppSymbols.ArrowBack,
                                                        contentDescription = null,
                                                        modifier = Modifier
                                                            .size(14.dp)
                                                            .rotate(180f),
                                                        tint = MaterialTheme.colorScheme.error
                                                    )
                                                    Text(
                                                        text = entry.newName.ifBlank { "—" },
                                                        style = MaterialTheme.typography.bodySmall,
                                                        fontWeight = FontWeight.Medium,
                                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                        modifier = Modifier.weight(1f, fill = false)
                                                    )
                                                }
                                                val conflict = entry.conflict
                                                run {
                                                    val conflictRes = when (conflict) {
                                                        BatchRenameConflict.EMPTY -> R.string.browser_batch_rename_conflict_empty
                                                        BatchRenameConflict.INVALID_CHARS -> R.string.browser_batch_rename_conflict_invalid
                                                        BatchRenameConflict.DUPLICATE_TARGET -> R.string.browser_batch_rename_conflict_duplicate
                                                        BatchRenameConflict.ALREADY_EXISTS -> R.string.browser_batch_rename_conflict_exists
                                                    }
                                                    Text(
                                                        text = stringResource(conflictRes),
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.error,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                            }

                                            entry.hasChanged -> {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                    modifier = Modifier.fillMaxWidth()
                                                ) {
                                                    Text(
                                                        text = entry.originalName,
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                        modifier = Modifier.weight(1f, fill = false)
                                                    )
                                                    Icon(
                                                        imageVector = AppSymbols.ArrowBack,
                                                        contentDescription = null,
                                                        modifier = Modifier
                                                            .size(14.dp)
                                                            .rotate(180f),
                                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                    Text(
                                                        text = entry.newName,
                                                        style = MaterialTheme.typography.bodySmall,
                                                        fontWeight = FontWeight.Medium,
                                                        color = MaterialTheme.colorScheme.primary,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                        modifier = Modifier.weight(1f, fill = false)
                                                    )
                                                }
                                            }

                                            else -> {
                                                Text(
                                                    text = entry.originalName,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                    }
                                    if (index < preview.items.lastIndex && !hasConflict) {
                                        HorizontalDivider(
                                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                                        )
                                    }
                                }
                            }
                        }
                }

                // Compact bottom action bar
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(R.string.action_cancel))
                    }
                    Button(
                        enabled = canApply,
                        onClick = { onApply(preview.items) }
                    ) {
                        Text(stringResource(R.string.browser_apply))
                    }
                }
            }
        }
    }
}
