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
import com.kerneldroid.karchiver.data.DEFAULT_DRAWER_TABS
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

private data class SeedColor(val color: Color, @StringRes val name: Int)

private val seedColors = listOf(
    SeedColor(Color(0xFFFFA79B), R.string.settings_seed_red),
    SeedColor(Color(0xFFFFB2BD), R.string.settings_seed_rose),
    SeedColor(Color(0xFFD7BBFC), R.string.settings_seed_purple),
    SeedColor(Color(0xFFC5C0FF), R.string.settings_seed_indigo),
    SeedColor(Color(0xFFB0C6FF), R.string.settings_seed_blue),
    SeedColor(Color(0xFF86D1EA), R.string.settings_seed_cyan),
    SeedColor(Color(0xFF82D5C7), R.string.settings_seed_teal),
    SeedColor(Color(0xFF9CD59F), R.string.settings_seed_green),
    SeedColor(Color(0xFFC3CD7C), R.string.settings_seed_chartreuse),
    SeedColor(Color(0xFFE8C16C), R.string.settings_seed_yellow),
    SeedColor(Color(0xFFFFB68D), R.string.settings_seed_orange)
)

private data class ThemeOption(val mode: ThemeMode, @StringRes val label: Int, val icon: AppSymbol)

private val themeOptions = listOf(
    ThemeOption(ThemeMode.SYSTEM, R.string.settings_theme_system, AppSymbols.BrightnessAuto),
    ThemeOption(ThemeMode.LIGHT, R.string.settings_theme_light, AppSymbols.LightMode),
    ThemeOption(ThemeMode.DARK, R.string.settings_theme_dark, AppSymbols.DarkMode),
    ThemeOption(ThemeMode.OLED, R.string.settings_theme_oled, AppSymbols.Contrast)
)

private val supportsDynamic = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S


@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingsAppearanceScreen(
    settings: AppSettings,
    repo: SettingsRepository,
    onBack: () -> Unit,
    barLifted: Boolean = false,
    onToggleBar: () -> Unit = {},
    showBack: Boolean = true
) {
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val context = LocalContext.current
    var language by remember { mutableStateOf(LocaleStore.selected(context)) }
    var showLanguage by remember { mutableStateOf(false) }
    var showResetDrawerConfirm by remember { mutableStateOf(false) }
    SettingsScaffold(stringResource(R.string.settings_category_appearance), onBack, barLifted, onToggleBar, showBack = showBack) {
        SectionHeader(stringResource(R.string.settings_section_theme_color))
        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            SegmentedListItem(
                onClick = {},
                shapes = ListItemDefaults.segmentedShapes(index = 0, count = 3),
                colors = ListItemDefaults.segmentedColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                leadingContent = {
                    AnimatedContent(themeOptions.first { it.mode == settings.themeMode }.icon, transitionSpec = { fadeIn(KArchiverMotion.fastFade) togetherWith fadeOut(KArchiverMotion.fastFade) }) {
                        Icon(it, null)
                    }
                },
                supportingContent = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                        modifier = Modifier.padding(top = 8.dp)
                    ) {
                        themeOptions.forEachIndexed { index, option ->
                            val selected = settings.themeMode == option.mode
                            ToggleButton(
                                checked = selected,
                                onCheckedChange = {
                                    if (!selected) haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                    scope.launch { repo.setThemeMode(option.mode) }
                                },
                                shapes = when (index) {
                                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                                    themeOptions.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .semantics { role = Role.RadioButton }
                            ) {
                                Icon(option.icon, stringResource(option.label))
                            }
                        }
                    }
                }
            ) {
                Text(stringResource(R.string.settings_theme))
            }
            SegmentedListItem(
                onClick = {
                    if (!supportsDynamic) return@SegmentedListItem
                    haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                    scope.launch {
                        if (settings.dynamicColor) {
                            repo.setSeedColor(seedColors.first().color.value.toLong())
                        } else {
                            repo.setDynamicColor(true)
                        }
                    }
                },
                shapes = ListItemDefaults.segmentedShapes(index = 1, count = 3),
                colors = ListItemDefaults.segmentedColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                leadingContent = { Icon(AppSymbols.Palette, null) },
                supportingContent = {
                    Text(
                        if (supportsDynamic) stringResource(R.string.settings_dynamic_color_subtitle)
                        else stringResource(R.string.settings_dynamic_color_requires)
                    )
                },
                trailingContent = {
                    Switch(
                        checked = settings.dynamicColor,
                        enabled = supportsDynamic,
                        onCheckedChange = { checked ->
                            haptics.performHapticFeedback(HapticFeedbackType.ToggleOn)
                            scope.launch {
                                if (checked) repo.setDynamicColor(true)
                                else repo.setSeedColor(
                                    settings.seedColor ?: seedColors.first().color.value.toLong()
                                )
                            }
                        }
                    )
                },
            ) {
                Text(stringResource(R.string.settings_dynamic_color))
            }
            SegmentedListItem(
                onClick = {},
                shapes = ListItemDefaults.segmentedShapes(index = 2, count = 3),
                colors = ListItemDefaults.segmentedColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                supportingContent = {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(bottom = 4.dp)
                    ) {
                        Text(
                            if (settings.dynamicColor || settings.seedColor == null) stringResource(R.string.settings_palette_dynamic)
                            else seedColors.firstOrNull { it.color.value.toLong() == settings.seedColor }?.let { stringResource(it.name) }
                                ?: stringResource(R.string.settings_palette_custom)
                        )
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            itemsIndexed(seedColors) { index, seed ->
                                val argb = seed.color.value.toLong()
                                val selected = !settings.dynamicColor && settings.seedColor == argb
                                val onSeedColor =
                                    if (seed.color.luminance() > 0.5f) Color(0xFF1C1B1F) else Color.White
                                ToggleButton(
                                    checked = selected,
                                    onCheckedChange = {
                                        if (!selected) haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                        scope.launch { repo.setSeedColor(argb) }
                                    },
                                    shapes = when (index) {
                                        0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                                        seedColors.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                                        else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                                    },
                                    colors = ToggleButtonDefaults.colors(
                                        containerColor = seed.color,
                                        contentColor = onSeedColor,
                                        checkedContainerColor = seed.color,
                                        checkedContentColor = onSeedColor
                                    ),
                                    modifier = Modifier
                                        .height(40.dp)
                                        .widthIn(min = 40.dp)
                                        .semantics { role = Role.RadioButton }
                                ) {
                                    AnimatedContent(selected, transitionSpec = { fadeIn(KArchiverMotion.fastFade) togetherWith fadeOut(KArchiverMotion.fastFade) }) { isSelected ->
                                        if (isSelected) {
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                Icon(
                                                    AppSymbols.Check,
                                                    null,
                                                    modifier = Modifier.size(20.dp)
                                                )
                                                Text(stringResource(seed.name), style = MaterialTheme.typography.labelLarge)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            ) {
                Text(stringResource(R.string.settings_custom_color))
            }
        }
        SectionHeader(stringResource(R.string.settings_section_interface))
        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            SettingSwitch(
                index = 0,
                count = 3,
                title = stringResource(R.string.settings_elevated_top_bar),
                subtitle = stringResource(R.string.settings_elevated_top_bar_subtitle),
                checked = settings.barLifted,
                onCheckedChange = { scope.launch { repo.setBarLifted(it) } }
            )
            SettingSwitch(
                index = 1,
                count = 3,
                title = stringResource(R.string.settings_micro_animations),
                subtitle = stringResource(R.string.settings_micro_animations_subtitle),
                checked = settings.microAnimations,
                onCheckedChange = { scope.launch { repo.setMicroAnimations(it) } }
            )
            SegmentedListItem(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                    showResetDrawerConfirm = true
                },
                shapes = ListItemDefaults.segmentedShapes(index = 2, count = 3),
                colors = ListItemDefaults.segmentedColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                leadingContent = { Icon(AppSymbols.Restore, null) },
                supportingContent = { Text(stringResource(R.string.settings_reset_drawer_tabs_subtitle)) },
                trailingContent = { Icon(AppSymbols.ChevronRight, null) }
            ) {
                Text(stringResource(R.string.settings_reset_drawer_tabs))
            }
        }
        SectionHeader(stringResource(R.string.settings_section_language))
        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            SegmentedListItem(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                    showLanguage = true
                },
                shapes = ListItemDefaults.segmentedShapes(index = 0, count = 1),
                colors = ListItemDefaults.segmentedColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                leadingContent = { Icon(AppSymbols.Translate, null) },
                supportingContent = { Text(stringResource(R.string.settings_language_subtitle)) },
                trailingContent = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            languageLabel(language),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Icon(AppSymbols.ChevronRight, null)
                    }
                },
            ) {
                Text(stringResource(R.string.settings_language))
            }
        }
    }

    if (showResetDrawerConfirm) {
        AlertDialog(
            onDismissRequest = { showResetDrawerConfirm = false },
            icon = { Icon(AppSymbols.Restore, null) },
            title = { Text(stringResource(R.string.settings_reset_drawer_tabs_title)) },
            text = { Text(stringResource(R.string.settings_reset_drawer_tabs_message)) },
            confirmButton = {
                TextButton(onClick = {
                    showResetDrawerConfirm = false
                    haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                    scope.launch { repo.setDrawerTabs(DEFAULT_DRAWER_TABS) }
                }) { Text(stringResource(R.string.settings_reset_drawer_tabs_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { showResetDrawerConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showLanguage) {
        AlertDialog(
            onDismissRequest = { showLanguage = false },
            title = { Text(stringResource(R.string.settings_language)) },
            text = {
                Column {
                    AppLanguage.entries.forEach { option ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (option != language) {
                                        language = option
                                        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                        context.findActivity()?.let { LocaleStore.applyLanguage(it, option) }
                                    }
                                    showLanguage = false
                                }
                                .padding(vertical = 12.dp)
                        ) {
                            RadioButton(selected = language == option, onClick = null)
                            Text(
                                languageLabel(option),
                                style = MaterialTheme.typography.bodyLarge,
                                modifier = Modifier.padding(start = 12.dp)
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showLanguage = false }) {
                    Text(stringResource(R.string.action_close))
                }
            }
        )
    }
}

@Composable
private fun languageLabel(language: AppLanguage): String = when (language) {
    AppLanguage.SYSTEM -> stringResource(R.string.language_system)
    AppLanguage.ENGLISH -> stringResource(R.string.language_en)
    AppLanguage.RUSSIAN -> stringResource(R.string.language_ru)
    AppLanguage.CHINESE -> stringResource(R.string.language_zh)
}

