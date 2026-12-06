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

enum class SettingsCategory(
    val route: String,
    @StringRes val title: Int,
    @StringRes val subtitle: Int,
    val icon: AppSymbol
) {
    APPEARANCE("settings/appearance", R.string.settings_category_appearance, R.string.settings_category_appearance_subtitle, AppSymbols.Palette),
    FILES("settings/files", R.string.settings_category_files, R.string.settings_category_files_subtitle, AppSymbols.SortByAlpha),
    ARCHIVES("settings/archives", R.string.settings_category_archives, R.string.settings_category_archives_subtitle, AppSymbols.FolderZip),
    SEARCH("settings/search", R.string.settings_category_search, R.string.settings_category_search_subtitle, AppSymbols.Search),
    STORAGE("settings/storage", R.string.settings_category_storage, R.string.settings_category_storage_subtitle, AppSymbols.Storage),
    ELEVATION("settings/elevation", R.string.settings_category_elevation, R.string.settings_category_elevation_subtitle, AppSymbols.Security),
    ABOUT("settings/about", R.string.settings_category_about, R.string.settings_category_about_subtitle, AppSymbols.Info)
}

internal data class SettingsCategoryGroup(
    @StringRes val title: Int,
    val categories: List<SettingsCategory>
)

internal val settingsCategoryGroups = listOf(
    SettingsCategoryGroup(
        R.string.settings_group_personalization,
        listOf(SettingsCategory.APPEARANCE)
    ),
    SettingsCategoryGroup(
        R.string.settings_group_files_archives,
        listOf(SettingsCategory.FILES, SettingsCategory.ARCHIVES, SettingsCategory.SEARCH)
    ),
    SettingsCategoryGroup(
        R.string.settings_group_system_storage,
        listOf(SettingsCategory.STORAGE, SettingsCategory.ELEVATION)
    ),
    SettingsCategoryGroup(
        R.string.settings_group_info,
        listOf(SettingsCategory.ABOUT)
    )
)

@Composable
internal fun categoryAccent(category: SettingsCategory): Pair<Color, Color> {
    val scheme = MaterialTheme.colorScheme
    return when (category) {
        SettingsCategory.APPEARANCE -> scheme.primaryContainer to scheme.onPrimaryContainer
        SettingsCategory.FILES,
        SettingsCategory.ARCHIVES,
        SettingsCategory.SEARCH -> scheme.secondaryContainer to scheme.onSecondaryContainer
        SettingsCategory.STORAGE,
        SettingsCategory.ELEVATION -> scheme.tertiaryContainer to scheme.onTertiaryContainer
        SettingsCategory.ABOUT -> scheme.surfaceContainerHighest to scheme.onSurfaceVariant
    }
}

@Composable
internal fun SettingsScaffold(
    title: String,
    onBack: () -> Unit,
    barLifted: Boolean = false,
    onToggleBar: () -> Unit = {},
    showBack: Boolean = true,
    content: @Composable () -> Unit
) {
    val haptics = LocalHapticFeedback.current
    if (showBack) BackHandler { onBack() }
    RoundedTopScaffold(
        barLifted = barLifted,
        topBar = {
            TopAppBar(
                modifier = Modifier.detectBarHold {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onToggleBar()
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent,
                    scrolledContainerColor = Color.Transparent
                ),
                title = { Text(title) },
                navigationIcon = {
                    if (showBack) {
                        IconButton(onClick = onBack) {
                            Icon(AppSymbols.ArrowBack, stringResource(R.string.settings_back))
                        }
                    }
                }
            )
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 840.dp)
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                content()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingsScreen(
    settings: AppSettings,
    onBack: () -> Unit,
    onOpen: (SettingsCategory) -> Unit,
    barLifted: Boolean = false,
    onToggleBar: () -> Unit = {}
) {
    SettingsScaffold(stringResource(R.string.settings_title), onBack, barLifted, onToggleBar) {
        settingsCategoryGroups.forEach { group ->
            SectionHeader(stringResource(group.title))
            Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                group.categories.forEachIndexed { index, category ->
                    val (container, onContainer) = categoryAccent(category)
                    SegmentedListItem(
                        onClick = { onOpen(category) },
                        shapes = ListItemDefaults.segmentedShapes(index = index, count = group.categories.size),
                        colors = ListItemDefaults.segmentedColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                        ),
                        contentPadding = PaddingValues(vertical = 14.dp, horizontal = 14.dp),
                        leadingContent = {
                            Icon(
                                category.icon,
                                null,
                                tint = onContainer,
                                modifier = Modifier
                                    .background(container, CircleShape)
                                    .padding(10.dp)
                            )
                        },
                        supportingContent = {
                            Text(
                                text = stringResource(category.subtitle),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        },
                        trailingContent = { Icon(AppSymbols.ChevronRight, null) }
                    ) {
                        Text(stringResource(category.title), style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
    }
}


@Composable
internal fun ChoiceRow(
    selected: Boolean,
    title: String,
    onSelect: () -> Unit,
    subtitle: String? = null,
    showSelection: Boolean = true
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .padding(vertical = 8.dp)
    ) {
        if (showSelection) {
            RadioButton(selected = selected, onClick = onSelect)
        }
        Column(modifier = Modifier.padding(start = if (showSelection) 12.dp else 0.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}


@Composable
internal fun SettingSwitch(
    index: Int,
    count: Int,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    interactionSource: MutableInteractionSource? = null,
    onLongClick: (() -> Unit)? = null
) {
    SegmentedListItem(
        onClick = { onCheckedChange(!checked) },
        modifier = modifier,
        shapes = ListItemDefaults.segmentedShapes(index = index, count = count),
        colors = ListItemDefaults.segmentedColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        supportingContent = { Text(subtitle) },
        trailingContent = {
            Switch(checked = checked, onCheckedChange = onCheckedChange)
        },
        interactionSource = interactionSource,
        onLongClick = onLongClick
    ) {
        Text(title)
    }
}


@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingsTwoPaneScreen(
    settings: AppSettings,
    repo: SettingsRepository,
    safAutoFallback: Boolean,
    onSetSafAutoFallback: (Boolean) -> Unit,
    safGrants: Map<String, Uri>,
    storageVolumes: List<AppVolume>,
    forcedSaf: Set<String>,
    onForgetGrant: (String) -> Unit,
    onSetForceSaf: (String, Boolean) -> Unit,
    onGrantPicked: (Uri, String) -> Unit,
    onBack: () -> Unit,
    barLifted: Boolean = false,
    onToggleBar: () -> Unit = {}
) {
    var selected by remember { mutableStateOf(SettingsCategory.APPEARANCE) }
    BackHandler { onBack() }
    Row(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
    ) {
        Column(
            modifier = Modifier
                .width(308.dp)
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
        ) {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent,
                    scrolledContainerColor = Color.Transparent
                ),
                title = { Text(stringResource(R.string.settings_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(AppSymbols.ArrowBack, stringResource(R.string.settings_back))
                    }
                }
            )
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                settingsCategoryGroups.forEach { group ->
                    SectionHeader(stringResource(group.title))
                    Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                        group.categories.forEachIndexed { index, category ->
                            val isSelected = category == selected
                            val (container, onContainer) = categoryAccent(category)
                            SegmentedListItem(
                                onClick = { selected = category },
                                shapes = ListItemDefaults.segmentedShapes(index = index, count = group.categories.size),
                                colors = ListItemDefaults.segmentedColors(
                                    containerColor = if (isSelected) MaterialTheme.colorScheme.secondaryContainer
                                    else MaterialTheme.colorScheme.surfaceContainerHigh
                                ),
                                contentPadding = PaddingValues(vertical = 12.dp, horizontal = 12.dp),
                                leadingContent = {
                                    Icon(
                                        category.icon,
                                        null,
                                        tint = if (isSelected) MaterialTheme.colorScheme.onSecondaryContainer else onContainer,
                                        modifier = Modifier
                                            .background(
                                                if (isSelected) MaterialTheme.colorScheme.secondary.copy(alpha = 0.16f)
                                                else container,
                                                CircleShape
                                            )
                                            .padding(8.dp)
                                    )
                                },
                                supportingContent = {
                                    Text(
                                        text = stringResource(category.subtitle),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (isSelected) MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            ) {
                                Text(
                                    stringResource(category.title),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (isSelected) MaterialTheme.colorScheme.onSecondaryContainer
                                    else MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }
            }
        }
        VerticalDivider(
            thickness = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
        )
        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
            AnimatedContent(
                targetState = selected,
                transitionSpec = {
                    fadeIn(KArchiverMotion.fastFade) togetherWith fadeOut(KArchiverMotion.fastFade)
                },
                label = "settingsTwoPaneDetail"
            ) { category ->
                when (category) {
                    SettingsCategory.APPEARANCE -> SettingsAppearanceScreen(
                        settings = settings,
                        repo = repo,
                        onBack = onBack,
                        barLifted = barLifted,
                        onToggleBar = onToggleBar,
                        showBack = false
                    )
                    SettingsCategory.FILES -> SettingsFilesScreen(
                        settings = settings,
                        repo = repo,
                        onBack = onBack,
                        barLifted = barLifted,
                        onToggleBar = onToggleBar,
                        showBack = false
                    )
                    SettingsCategory.ARCHIVES -> SettingsArchivesScreen(
                        settings = settings,
                        repo = repo,
                        onBack = onBack,
                        barLifted = barLifted,
                        onToggleBar = onToggleBar,
                        showBack = false
                    )
                    SettingsCategory.SEARCH -> SettingsSearchScreen(
                        settings = settings,
                        repo = repo,
                        onBack = onBack,
                        barLifted = barLifted,
                        onToggleBar = onToggleBar,
                        showBack = false
                    )
                    SettingsCategory.STORAGE -> SettingsStorageScreen(
                        safAutoFallback = safAutoFallback,
                        onSetSafAutoFallback = onSetSafAutoFallback,
                        safGrants = safGrants,
                        storageVolumes = storageVolumes,
                        forcedSaf = forcedSaf,
                        onForgetGrant = onForgetGrant,
                        onSetForceSaf = onSetForceSaf,
                        onGrantPicked = onGrantPicked,
                        onBack = onBack,
                        barLifted = barLifted,
                        onToggleBar = onToggleBar,
                        showBack = false
                    )
                    SettingsCategory.ELEVATION -> SettingsElevationScreen(
                        settings = settings,
                        repo = repo,
                        onBack = onBack,
                        barLifted = barLifted,
                        onToggleBar = onToggleBar,
                        showBack = false
                    )
                    SettingsCategory.ABOUT -> SettingsAboutScreen(
                        onBack = onBack,
                        barLifted = barLifted,
                        onToggleBar = onToggleBar,
                        showBack = false
                    )
                }
            }
        }
    }
}
