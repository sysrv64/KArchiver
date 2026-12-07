package com.kerneldroid.karchiver.presentation.settings

import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.AppSymbol
import com.kerneldroid.karchiver.presentation.components.Icon
import com.kerneldroid.karchiver.presentation.components.SymbolIcon

import android.app.Activity
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kerneldroid.karchiver.BuildConfig
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import com.kerneldroid.karchiver.data.AppSettings
import com.kerneldroid.karchiver.data.AppLanguage
import com.kerneldroid.karchiver.data.CompressFormat
import com.kerneldroid.karchiver.data.CompressionLevels
import com.kerneldroid.karchiver.data.CompressionMarker
import com.kerneldroid.karchiver.data.LocaleStore
import com.kerneldroid.karchiver.data.compressionLevel
import com.kerneldroid.karchiver.data.defaultCompressFormatEnum
import com.kerneldroid.karchiver.data.findActivity
import com.kerneldroid.karchiver.data.log.LogReport
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.SortBy
import com.kerneldroid.karchiver.data.ThemeMode
import com.kerneldroid.karchiver.data.elevation.RootEngine
import com.kerneldroid.karchiver.data.elevation.RootStatus
import com.kerneldroid.karchiver.data.elevation.ShizukuEngine
import com.kerneldroid.karchiver.data.elevation.ShizukuEngine.ShizukuStatus
import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.data.storage.VolumeKind
import com.kerneldroid.karchiver.presentation.components.RoundedTopScaffold
import com.kerneldroid.karchiver.presentation.components.SectionHeader
import com.kerneldroid.karchiver.presentation.components.sortLabel
import com.kerneldroid.karchiver.presentation.components.detectBarHold
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val scanSizes = listOf(1, 5, 20, 100)


@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingsFilesScreen(
    settings: AppSettings,
    repo: SettingsRepository,
    onBack: () -> Unit,
    barLifted: Boolean = false,
    onToggleBar: () -> Unit = {},
    showBack: Boolean = true
) {
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    SettingsScaffold(stringResource(R.string.settings_category_files), onBack, barLifted, onToggleBar, showBack = showBack) {
        SectionHeader(stringResource(R.string.settings_section_sorting_view))
        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            SegmentedListItem(
                onClick = {},
                shapes = ListItemDefaults.segmentedShapes(index = 0, count = 4),
                colors = ListItemDefaults.segmentedColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                leadingContent = { Icon(AppSymbols.SortByAlpha, null) },
                supportingContent = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                        modifier = Modifier.padding(top = 8.dp)
                    ) {
                        SortBy.entries.forEachIndexed { index, sort ->
                            val selected = settings.defaultSort == sort
                            ToggleButton(
                                checked = selected,
                                onCheckedChange = {
                                    if (!selected) haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                    scope.launch { repo.setDefaultSort(sort) }
                                },
                                shapes = when (index) {
                                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                                    SortBy.entries.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .semantics { role = Role.RadioButton }
                            ) {
                                Text(sortLabel(sort), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            ) {
                Text(stringResource(R.string.settings_default_sort))
            }
            SettingSwitch(
                index = 1,
                count = 4,
                title = stringResource(R.string.settings_folders_first),
                subtitle = stringResource(R.string.settings_folders_first_subtitle),
                checked = settings.foldersFirst,
                onCheckedChange = { scope.launch { repo.setFoldersFirst(it) } }
            )
            SegmentedListItem(
                onClick = {},
                shapes = ListItemDefaults.segmentedShapes(index = 2, count = 4),
                colors = ListItemDefaults.segmentedColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                leadingContent = {
                    Icon(
                        if (settings.defaultView == "grid") AppSymbols.ViewModule
                        else AppSymbols.ViewList,
                        null
                    )
                },
                supportingContent = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                        modifier = Modifier.padding(top = 8.dp)
                    ) {
                        val listSelected = settings.defaultView != "grid"
                        ToggleButton(
                            checked = listSelected,
                            onCheckedChange = {
                                if (!listSelected) haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                scope.launch { repo.setDefaultView("list") }
                            },
                            shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                            modifier = Modifier
                                .weight(1f)
                                .semantics { role = Role.RadioButton }
                        ) {
                            Text(stringResource(R.string.settings_view_list), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        ToggleButton(
                            checked = !listSelected,
                            onCheckedChange = {
                                if (listSelected) haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                scope.launch { repo.setDefaultView("grid") }
                            },
                            shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                            modifier = Modifier
                                .weight(1f)
                                .semantics { role = Role.RadioButton }
                        ) {
                            Text(stringResource(R.string.settings_view_grid), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            ) {
                Text(stringResource(R.string.settings_default_view))
            }
            SettingSwitch(
                index = 3,
                count = 4,
                title = stringResource(R.string.settings_file_name_display),
                subtitle = stringResource(R.string.settings_file_name_display_subtitle),
                checked = settings.equalShapes,
                onCheckedChange = { scope.launch { repo.setEqualShapes(it) } }
            )
        }
        SectionHeader(stringResource(R.string.settings_section_browsing))
        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            SettingSwitch(
                index = 0,
                count = 7,
                title = stringResource(R.string.settings_open_last_folder),
                subtitle = stringResource(R.string.settings_open_last_folder_subtitle),
                checked = settings.openLastFolder,
                onCheckedChange = { scope.launch { repo.setOpenLastFolder(it) } }
            )
            SettingSwitch(
                index = 1,
                count = 7,
                title = stringResource(R.string.settings_auto_refresh),
                subtitle = stringResource(R.string.settings_auto_refresh_subtitle),
                checked = settings.autoRefresh,
                onCheckedChange = { scope.launch { repo.setAutoRefresh(it) } }
            )
            SettingSwitch(
                index = 2,
                count = 7,
                title = stringResource(R.string.settings_hide_hidden),
                subtitle = stringResource(R.string.settings_hide_hidden_subtitle),
                checked = settings.hideHidden,
                onCheckedChange = { scope.launch { repo.setHideHidden(it) } }
            )
            SettingSwitch(
                index = 3,
                count = 7,
                title = stringResource(R.string.settings_see_devices),
                subtitle = stringResource(R.string.settings_see_devices_subtitle),
                checked = settings.seeDevicesInUi,
                onCheckedChange = { scope.launch { repo.setSeeDevicesInUi(it) } }
            )
            SettingSwitch(
                index = 4,
                count = 7,
                title = stringResource(R.string.settings_thematic_icons),
                subtitle = stringResource(R.string.settings_thematic_icons_subtitle),
                checked = settings.thematicIcons,
                onCheckedChange = { scope.launch { repo.setThematicIcons(it) } }
            )
            SettingSwitch(
                index = 5,
                count = 7,
                title = stringResource(R.string.settings_apk_svg_previews),
                subtitle = stringResource(R.string.settings_apk_svg_previews_subtitle),
                checked = settings.apkSvgPreviews,
                onCheckedChange = { scope.launch { repo.setApkSvgPreviews(it) } }
            )
            SettingSwitch(
                index = 6,
                count = 7,
                title = stringResource(R.string.settings_quick_icon_select),
                subtitle = stringResource(R.string.settings_quick_icon_select_subtitle),
                checked = settings.quickIconSelect,
                onCheckedChange = { scope.launch { repo.setQuickIconSelect(it) } }
            )
        }
        SectionHeader(stringResource(R.string.settings_section_safety_clipboard))
        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            SettingSwitch(
                index = 0,
                count = 2,
                title = stringResource(R.string.settings_confirm_delete),
                subtitle = stringResource(R.string.settings_confirm_delete_subtitle),
                checked = settings.confirmDelete,
                onCheckedChange = { scope.launch { repo.setConfirmDelete(it) } }
            )
            SettingSwitch(
                index = 1,
                count = 2,
                title = stringResource(R.string.settings_quote_paths),
                subtitle = stringResource(R.string.settings_quote_paths_subtitle),
                checked = settings.copyPathQuotes,
                onCheckedChange = { scope.launch { repo.setCopyPathQuotes(it) } }
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingsSearchScreen(
    settings: AppSettings,
    repo: SettingsRepository,
    onBack: () -> Unit,
    barLifted: Boolean = false,
    onToggleBar: () -> Unit = {},
    showBack: Boolean = true
) {
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    SettingsScaffold(stringResource(R.string.settings_category_search), onBack, barLifted, onToggleBar, showBack = showBack) {
        SectionHeader(stringResource(R.string.settings_section_search_scope))
        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            SettingSwitch(
                index = 0,
                count = 2,
                title = stringResource(R.string.settings_search_in_content),
                subtitle = stringResource(R.string.settings_search_in_content_subtitle),
                checked = settings.searchInContent,
                onCheckedChange = { scope.launch { repo.setSearchInContent(it) } }
            )
            SettingSwitch(
                index = 1,
                count = 2,
                title = stringResource(R.string.settings_search_in_archives),
                subtitle = stringResource(R.string.settings_search_in_archives_subtitle),
                checked = settings.searchInArchives,
                onCheckedChange = { scope.launch { repo.setSearchInArchives(it) } }
            )
        }
        SectionHeader(stringResource(R.string.settings_section_search_limits))
        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            SettingSwitch(
                index = 0,
                count = 2,
                title = stringResource(R.string.settings_search_case_sensitive),
                subtitle = stringResource(R.string.settings_search_case_sensitive_subtitle),
                checked = settings.searchCaseSensitive,
                onCheckedChange = { scope.launch { repo.setSearchCaseSensitive(it) } }
            )
            SegmentedListItem(
                onClick = {},
                shapes = ListItemDefaults.segmentedShapes(index = 1, count = 2),
                colors = ListItemDefaults.segmentedColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                supportingContent = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                        modifier = Modifier.padding(top = 8.dp)
                    ) {
                        scanSizes.forEachIndexed { index, size ->
                            val selected = settings.searchMaxScanMb == size
                            ToggleButton(
                                checked = selected,
                                onCheckedChange = {
                                    if (!selected) haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                    scope.launch { repo.setSearchMaxScanMb(size) }
                                },
                                shapes = when (index) {
                                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                                    scanSizes.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .semantics { role = Role.RadioButton }
                            ) {
                                Text(stringResource(R.string.settings_scan_size_mb, size), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            ) {
                Text(stringResource(R.string.settings_scan_limit))
            }
        }
        Text(
            stringResource(R.string.settings_search_help),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp)
        )
    }
}


@Composable
private fun compressionMarkerLabel(marker: CompressionMarker): String = when (marker) {
    CompressionMarker.STORE -> stringResource(R.string.settings_archives_marker_store)
    CompressionMarker.FASTEST -> stringResource(R.string.settings_archives_marker_fastest)
    CompressionMarker.BEST -> stringResource(R.string.settings_archives_marker_best)
    CompressionMarker.PLAIN -> ""
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingsArchivesScreen(
    settings: AppSettings,
    repo: SettingsRepository,
    onBack: () -> Unit,
    barLifted: Boolean = false,
    onToggleBar: () -> Unit = {},
    showBack: Boolean = true
) {
    val scope = rememberCoroutineScope()
    val formats = CompressionLevels.supportedFormats()
    val defaultFormat = settings.defaultCompressFormatEnum()
    var showDefaultFormatPicker by remember { mutableStateOf(false) }
    var showLevelFormatPicker by remember { mutableStateOf(false) }
    var levelFormat by remember { mutableStateOf<CompressFormat?>(null) }

    SettingsScaffold(stringResource(R.string.settings_category_archives), onBack, barLifted, onToggleBar, showBack = showBack) {
        SectionHeader(stringResource(R.string.settings_archives_section_general))
        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            SegmentedListItem(
                onClick = { showDefaultFormatPicker = true },
                shapes = ListItemDefaults.segmentedShapes(index = 0, count = 2),
                colors = ListItemDefaults.segmentedColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                leadingContent = { Icon(AppSymbols.FolderZip, null) },
                supportingContent = { Text(defaultFormat.label) },
                trailingContent = { Icon(AppSymbols.ChevronRight, null) }
            ) {
                Text(stringResource(R.string.settings_archives_default_format))
            }
            SegmentedListItem(
                onClick = { showLevelFormatPicker = true },
                shapes = ListItemDefaults.segmentedShapes(index = 1, count = 2),
                colors = ListItemDefaults.segmentedColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                leadingContent = { Icon(AppSymbols.Compress, null) },
                supportingContent = { Text(stringResource(R.string.settings_archives_level_summary)) },
                trailingContent = { Icon(AppSymbols.ChevronRight, null) }
            ) {
                Text(stringResource(R.string.settings_archives_compression_level))
            }
        }
        Text(
            stringResource(R.string.settings_archives_tar_no_level),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp)
        )
    }

    if (showDefaultFormatPicker) {
        AlertDialog(
            onDismissRequest = { showDefaultFormatPicker = false },
            icon = { Icon(AppSymbols.FolderZip, null) },
            title = { Text(stringResource(R.string.settings_archives_default_format)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    CompressFormat.entries.forEach { format ->
                        ChoiceRow(
                            selected = format == defaultFormat,
                            title = format.label,
                            onSelect = {
                                scope.launch { repo.setDefaultCompressFormat(format) }
                                showDefaultFormatPicker = false
                            }
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showDefaultFormatPicker = false }) {
                    Text(stringResource(R.string.action_close))
                }
            }
        )
    }

    if (showLevelFormatPicker) {
        AlertDialog(
            onDismissRequest = { showLevelFormatPicker = false },
            icon = { Icon(AppSymbols.Compress, null) },
            title = { Text(stringResource(R.string.settings_archives_choose_format_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        stringResource(R.string.settings_archives_level_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    formats.forEach { format ->
                        val level = settings.compressionLevel(format)
                        ChoiceRow(
                            selected = false,
                            title = format.label,
                            subtitle = stringResource(R.string.settings_archives_current_level, "$level"),
                            showSelection = false,
                            onSelect = {
                                showLevelFormatPicker = false
                                levelFormat = format
                            }
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showLevelFormatPicker = false }) {
                    Text(stringResource(R.string.action_close))
                }
            }
        )
    }

    levelFormat?.let { format ->
        val spec = CompressionLevels.spec(format)
        if (spec != null) {
            val current = settings.compressionLevel(format)
            AlertDialog(
                onDismissRequest = { levelFormat = null },
                icon = { Icon(AppSymbols.Compress, null) },
                title = {
                    Text(stringResource(R.string.settings_archives_choose_level_title, format.label))
                },
                text = {
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 320.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        items((spec.min..spec.max).toList()) { level ->
                            val marker = compressionMarkerLabel(CompressionLevels.marker(format, level))
                            ChoiceRow(
                                selected = level == current,
                                title = "$level",
                                subtitle = marker.takeIf { it.isNotEmpty() },
                                onSelect = {
                                    scope.launch { repo.setCompressionLevel(format, level) }
                                    levelFormat = null
                                }
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { levelFormat = null }) {
                        Text(stringResource(R.string.action_close))
                    }
                }
            )
        }
    }
}

