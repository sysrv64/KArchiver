package com.kerneldroid.karchiver.presentation.browser

import android.os.StatFs
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import com.kerneldroid.karchiver.presentation.components.StableAlertDialog as AlertDialog
import com.kerneldroid.karchiver.presentation.components.DialogScrollColumn
import com.kerneldroid.karchiver.presentation.components.rememberDialogChildAction
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.CompressFormat
import com.kerneldroid.karchiver.data.CompressionLevels
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.formatBytes
import com.kerneldroid.karchiver.data.normalizeArchiveName
import com.kerneldroid.karchiver.data.suggestedArchiveName
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.Icon
import com.kerneldroid.karchiver.presentation.components.horizontalEdgeFade
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun BrowserCompressFlow(
    visible: Boolean,
    vm: BrowserViewModel,
    currentDir: File,
    selectedItems: List<FileItem>,
    defaultCompressFormat: CompressFormat,
    snackbar: SnackbarHostState,
    scope: CoroutineScope,
    onDismiss: () -> Unit
) {
    if (!visible) return

    val context = LocalContext.current
    val resources = LocalResources.current
    val haptics = LocalHapticFeedback.current
    val defaultArchiveBase = stringResource(R.string.browser_default_archive_base)
    val initialArchiveName = remember(selectedItems, defaultCompressFormat, defaultArchiveBase) {
        suggestedArchiveName(selectedItems.map { it.name }, defaultCompressFormat, defaultArchiveBase)
    }
    var name by rememberSaveable(initialArchiveName) { mutableStateOf(initialArchiveName) }
    val compressionPassword = remember { TextFieldState() }
    var format by remember { mutableStateOf(defaultCompressFormat) }
    var encryptFileList by remember { mutableStateOf(true) }
    val hasPassword by remember { derivedStateOf { format.supportsPassword && compressionPassword.text.isNotEmpty() } }
    LaunchedEffect(format) {
        if (!format.supportsPassword && compressionPassword.text.isNotEmpty()) {
            compressionPassword.edit { replace(0, length, "") }
        }
    }
    LaunchedEffect(hasPassword) {
        if (!hasPassword) encryptFileList = true
    }
    val encryptHeader = format == CompressFormat.SEVEN_Z && hasPassword && encryptFileList
    var compressDestDir by remember(currentDir.absolutePath) { mutableStateOf(currentDir) }
    var showCompressFolderPicker by remember { mutableStateOf(false) }
    var selectedLevel by remember(format) { mutableIntStateOf(vm.defaultCompressionLevelFor(format)) }
    var splitSizeBytes by remember { mutableLongStateOf(0L) }
    val formatScroll = rememberScrollState()
    val levelScroll = rememberScrollState()
    val splitScroll = rememberScrollState()
    val finalName = normalizeArchiveName(name.ifBlank { defaultArchiveBase }, format)
    val spaceCheck by produceState<Pair<Long, Long>?>(initialValue = null, selectedItems, compressDestDir.absolutePath) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val needed = selectedItems.sumOf { item ->
                    if (item.isDirectory) {
                        safeDirSizeBytes(item.file)
                    } else {
                        item.size
                    }
                }
                val stat = StatFs(compressDestDir.absolutePath)
                needed to stat.availableBytes
            }.getOrNull()
        }
    }
    val levelSpec = CompressionLevels.spec(format)
    var lastLevelSpec by remember { mutableStateOf(levelSpec) }
    if (levelSpec != null) lastLevelSpec = levelSpec

    AlertDialog(
        secureContent = format.supportsPassword,
        stableWidth = true,
        animateSize = false,
        onDismissRequest = onDismiss,
        icon = { Icon(AppSymbols.Archive, null) },
        title = { Text(stringResource(R.string.browser_compress_title)) },
        text = {
            val pickFolder = rememberDialogChildAction(selectedItems.map { it.file.absolutePath }) { showCompressFolderPicker = true }
            val lowSpacePair = spaceCheck?.takeIf { (neededBytes, freeBytes) -> neededBytes > freeBytes && freeBytes >= 0L }
            var lastLowSpacePair by remember { mutableStateOf(lowSpacePair) }
            if (lowSpacePair != null) lastLowSpacePair = lowSpacePair
            DialogScrollColumn(spacing = 0.dp) {
                // Intentional design: keep option chips in a single horizontally scrollable row
                // with edge fade so the dialog stays vertically compact. Do not wrap with FlowRow.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalEdgeFade(formatScroll)
                        .horizontalScroll(formatScroll),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CompressFormat.entries.forEach { entry ->
                        FilterChip(
                            shapes = FilterChipDefaults.shapes(),
                            selected = format == entry,
                            onClick = {
                                format = entry
                                name = normalizeArchiveName(name.ifBlank { defaultArchiveBase }, entry)
                                if (entry != CompressFormat.ZIP) splitSizeBytes = 0L
                            },
                            label = { Text(entry.label) }
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.browser_archive_name)) },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(12.dp))
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .clickable(onClick = pickFolder)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            AppSymbols.FolderOpen,
                            null,
                            modifier = Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                stringResource(R.string.browser_destination),
                                style = MaterialTheme.typography.labelMedium
                            )
                            Text(
                                compressDestDir.absolutePath,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Icon(
                            AppSymbols.ChevronRight,
                            null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                ExtractOptionVisibility(levelSpec != null, topSpacing = 12.dp) {
                    val activeLevelSpec = lastLevelSpec
                    if (activeLevelSpec != null) {
                        val fastLevel = if (activeLevelSpec.zeroMeansStore) maxOf(activeLevelSpec.min, 1) else activeLevelSpec.min
                        val levelPresets = buildList {
                            if (activeLevelSpec.zeroMeansStore) {
                                add(0 to R.string.browser_compress_level_store)
                            }
                            add(fastLevel to R.string.browser_compress_level_fast)
                            add(activeLevelSpec.default to R.string.browser_compress_level_normal)
                            add(activeLevelSpec.max to R.string.browser_compress_level_best)
                        }.distinctBy { it.first }
                        val configuredLevel = remember(format) { vm.defaultCompressionLevelFor(format) }
                        val presetLevels = remember(levelPresets) { levelPresets.map { it.first }.toSet() }
                        val customLevel = configuredLevel.takeIf { it !in presetLevels }
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                stringResource(R.string.browser_compress_level_label),
                                style = MaterialTheme.typography.labelMedium
                            )
                            // Intentional design: single-line scrollable chip row with edge fade.
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalEdgeFade(levelScroll)
                                    .horizontalScroll(levelScroll),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                levelPresets.forEach { (lvl, labelRes) ->
                                    FilterChip(
                                        shapes = FilterChipDefaults.shapes(),
                                        selected = selectedLevel == lvl,
                                        onClick = { selectedLevel = lvl },
                                        label = { Text(stringResource(labelRes)) }
                                    )
                                }
                                if (customLevel != null) {
                                    val customLabel = stringResource(R.string.settings_palette_custom)
                                    FilterChip(
                                        shapes = FilterChipDefaults.shapes(),
                                        selected = selectedLevel == customLevel,
                                        onClick = { selectedLevel = customLevel },
                                        label = { Text("$customLabel ($customLevel)") }
                                    )
                                }
                            }
                        }
                    }
                }
                ExtractOptionVisibility(format == CompressFormat.ZIP, topSpacing = 12.dp) {
                    val splitOptions = listOf(
                        0L to R.string.browser_split_off,
                        10L * 1024L * 1024L to R.string.browser_split_10mb,
                        50L * 1024L * 1024L to R.string.browser_split_50mb,
                        100L * 1024L * 1024L to R.string.browser_split_100mb,
                        500L * 1024L * 1024L to R.string.browser_split_500mb
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            stringResource(R.string.browser_split_zip_label),
                            style = MaterialTheme.typography.labelMedium
                        )
                        // Intentional design: single-line scrollable chip row with edge fade.
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalEdgeFade(splitScroll)
                                .horizontalScroll(splitScroll),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            splitOptions.forEach { (bytes, labelRes) ->
                                FilterChip(
                                    shapes = FilterChipDefaults.shapes(),
                                    selected = splitSizeBytes == bytes,
                                    onClick = { splitSizeBytes = bytes },
                                    label = { Text(stringResource(labelRes)) }
                                )
                            }
                        }
                    }
                }
                ExtractOptionVisibility(lowSpacePair != null, topSpacing = 12.dp) {
                    val activeLowSpacePair = lastLowSpacePair
                    if (activeLowSpacePair != null) {
                        val (neededBytes, freeBytes) = activeLowSpacePair
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(AppSymbols.Warning, null, Modifier.size(18.dp))
                                Text(
                                    text = stringResource(
                                        R.string.browser_low_space_warning,
                                        formatBytes(neededBytes),
                                        formatBytes(freeBytes)
                                    ),
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        }
                    }
                }
                ExtractOptionVisibility(format.supportsPassword, topSpacing = 12.dp) {
                    Column(verticalArrangement = Arrangement.Top) {
                        CompressionPasswordField(
                            state = compressionPassword,
                            label = stringResource(R.string.browser_password_optional)
                        )
                        ExtractOptionVisibility(format == CompressFormat.SEVEN_Z, topSpacing = 10.dp) {
                            EncryptFileListOption(
                                checked = encryptHeader,
                                enabled = hasPassword,
                                onCheckedChange = {
                                    haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                    encryptFileList = it
                                }
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        Text(
                            stringResource(R.string.browser_password_aes_note),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                ExtractOptionVisibility(!format.supportsPassword, topSpacing = 12.dp) {
                    Text(
                        stringResource(R.string.browser_password_unsupported, format.label),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    stringResource(R.string.browser_will_be_created, "${compressDestDir.absolutePath}/$finalName"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(enabled = isArchiveOutputName(name.ifBlank { defaultArchiveBase }) && isArchiveOutputName(finalName), onClick = {
                val chosenName = finalName
                val chosenFormat = format
                val chosenPassword = if (chosenFormat.supportsPassword) compressionPassword.text.toString() else ""
                val chosenEncryptHeader = encryptHeader
                val chosenDestDir = compressDestDir
                val chosenLevel = if (levelSpec != null) selectedLevel else null
                val chosenSplit = if (chosenFormat == CompressFormat.ZIP) splitSizeBytes else 0L
                onDismiss()
                vm.startCompress(
                    context = context,
                    name = chosenName,
                    format = chosenFormat,
                    password = chosenPassword,
                    encryptHeader = chosenEncryptHeader,
                    destDir = chosenDestDir,
                    levelOverride = chosenLevel,
                    splitSizeBytes = chosenSplit
                ) { r ->
                    scope.launch {
                        snackbar.showSnackbar(
                            resources.getString(
                                vm.archiveOpMessage(r.exceptionOrNull(), R.string.browser_archive_created, R.string.browser_compression_failed)
                            )
                        )
                    }
                }
            }) { Text(stringResource(R.string.action_compress)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } }
    )
    if (showCompressFolderPicker) {
        FolderPickerDialog(
            startDir = compressDestDir,
            vm = vm,
            onPick = {
                compressDestDir = it
                showCompressFolderPicker = false
            },
            onDismiss = { showCompressFolderPicker = false }
        )
    }
}

private fun safeDirSizeBytes(root: File, maxEntries: Int = 25_000): Long {
    var total = 0L
    var visited = 0
    val stack = ArrayDeque<File>()
    stack.addLast(root)
    while (stack.isNotEmpty() && visited < maxEntries) {
        val current = stack.removeLast()
        val isSymlink = runCatching { Files.isSymbolicLink(current.toPath()) }.getOrDefault(false)
        if (isSymlink) continue
        visited++
        if (current.isFile) {
            total += current.length().coerceAtLeast(0L)
        } else if (current.isDirectory) {
            val children = current.listFiles() ?: continue
            for (child in children) {
                if (visited + stack.size >= maxEntries) break
                stack.addLast(child)
            }
        }
    }
    return total
}
