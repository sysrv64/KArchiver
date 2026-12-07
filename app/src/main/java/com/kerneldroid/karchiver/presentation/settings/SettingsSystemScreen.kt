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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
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
import com.kerneldroid.karchiver.data.elevation.NightzukuEngine
import com.kerneldroid.karchiver.data.elevation.NightzukuEngine.NightzukuStatus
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

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingsStorageScreen(
    safAutoFallback: Boolean = true,
    onSetSafAutoFallback: (Boolean) -> Unit = {},
    safGrants: Map<String, Uri> = emptyMap(),
    storageVolumes: List<AppVolume> = emptyList(),
    forcedSaf: Set<String> = emptySet(),
    onForgetGrant: (String) -> Unit = {},
    onSetForceSaf: (String, Boolean) -> Unit = { _, _ -> },
    onGrantPicked: (Uri, String) -> Unit = { _, _ -> },
    onBack: () -> Unit,
    barLifted: Boolean = false,
    onToggleBar: () -> Unit = {},
    showBack: Boolean = true
) {
    SettingsScaffold(stringResource(R.string.settings_category_storage), onBack, barLifted, onToggleBar, showBack = showBack) {
        StorageSection(
            safAutoFallback = safAutoFallback,
            onSetSafAutoFallback = onSetSafAutoFallback,
            safGrants = safGrants,
            volumes = storageVolumes,
            forcedSaf = forcedSaf,
            onForgetGrant = onForgetGrant,
            onSetForceSaf = onSetForceSaf,
            onGrantPicked = onGrantPicked
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingsElevationScreen(
    settings: AppSettings,
    repo: SettingsRepository,
    onBack: () -> Unit,
    barLifted: Boolean = false,
    onToggleBar: () -> Unit = {},
    showBack: Boolean = true
) {
    val scope = rememberCoroutineScope()
    val activity = LocalContext.current.findActivity()
    val lifecycleOwner = LocalLifecycleOwner.current
    var showElevationDialog by remember { mutableStateOf(false) }
    val rootStatus by RootEngine.status.collectAsStateWithLifecycle(initialValue = RootStatus.Unknown)
    val shizukuStatus by ShizukuEngine.status.collectAsStateWithLifecycle(initialValue = ShizukuStatus.NoBinder)
    val nightzukuStatus by NightzukuEngine.status.collectAsStateWithLifecycle(initialValue = NightzukuStatus.NotRunning)

    LaunchedEffect(settings.elevationMode, showElevationDialog) {
        if (showElevationDialog || settings.elevationMode == "nightzuku") {
            NightzukuEngine.refresh()
        }
        if (showElevationDialog || settings.elevationMode == "shizuku") {
            ShizukuEngine.refresh()
        }
        if (settings.elevationMode == "root") {
            RootEngine.refresh()
        }
    }

    DisposableEffect(lifecycleOwner, settings.elevationMode) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch {
                    when (settings.elevationMode) {
                        "nightzuku" -> NightzukuEngine.refresh()
                        "shizuku" -> ShizukuEngine.refresh()
                        "root" -> RootEngine.refresh()
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    SettingsScaffold(stringResource(R.string.settings_category_elevation), onBack, barLifted, onToggleBar, showBack = showBack) {
        SectionHeader(stringResource(R.string.settings_section_privileged_access))
        val needsPermissionRequest =
            (settings.elevationMode == "nightzuku" && nightzukuStatus == NightzukuStatus.PermissionRequired) ||
                (settings.elevationMode == "shizuku" && shizukuStatus == ShizukuStatus.PermissionRequired)
        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            SegmentedListItem(
                onClick = { showElevationDialog = true },
                shapes = ListItemDefaults.segmentedShapes(index = 0, count = 1),
                colors = ListItemDefaults.segmentedColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                leadingContent = { Icon(AppSymbols.Security, null) },
                supportingContent = {
                    Text(
                        when (settings.elevationMode) {
                            "shizuku" -> stringResource(R.string.settings_elevation_shizuku_status, shizukuStatusLabel(shizukuStatus))
                            "nightzuku" -> stringResource(R.string.settings_elevation_nightzuku_status, nightzukuStatusLabel(nightzukuStatus))
                            "root" -> stringResource(R.string.settings_elevation_root_status, rootStatusLabel(rootStatus))
                            else -> stringResource(R.string.settings_elevation_off)
                        }
                    )
                },
                trailingContent = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (needsPermissionRequest) {
                            TextButton(
                                enabled = activity != null,
                                onClick = {
                                    activity?.let { act ->
                                        if (settings.elevationMode == "nightzuku") {
                                            NightzukuEngine.requestPermission(act)
                                        } else {
                                            ShizukuEngine.requestPermission(act)
                                        }
                                    }
                                }
                            ) {
                                Text(stringResource(R.string.settings_elevation_request))
                            }
                        }
                        Icon(AppSymbols.ChevronRight, null)
                    }
                }
            ) {
                Text(stringResource(R.string.settings_category_elevation))
            }
        }
        if (settings.elevationMode != "off") {
            SectionHeader(stringResource(R.string.settings_section_elevated_scopes))
            Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                SettingSwitch(
                    index = 0,
                    count = 3,
                    title = stringResource(R.string.settings_scope_android_data),
                    subtitle = stringResource(R.string.settings_scope_android_data_subtitle),
                    checked = settings.elevatedAndroidData,
                    onCheckedChange = { scope.launch { repo.setElevatedAndroidData(it) } }
                )
                SettingSwitch(
                    index = 1,
                    count = 3,
                    title = stringResource(R.string.settings_scope_system_paths),
                    subtitle = stringResource(R.string.settings_scope_system_paths_subtitle),
                    checked = settings.elevatedSystemPaths,
                    onCheckedChange = { scope.launch { repo.setElevatedSystemPaths(it) } }
                )
                SettingSwitch(
                    index = 2,
                    count = 3,
                    title = stringResource(R.string.settings_scope_write_access),
                    subtitle = stringResource(R.string.settings_scope_write_access_subtitle),
                    checked = settings.elevatedWriteAccess,
                    onCheckedChange = { scope.launch { repo.setElevatedWriteAccess(it) } }
                )
            }
        }
    }
    if (showElevationDialog) {
        AlertDialog(
            onDismissRequest = { showElevationDialog = false },
            icon = { Icon(AppSymbols.Security, null) },
            title = { Text(stringResource(R.string.settings_category_elevation)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    ChoiceRow(
                        selected = settings.elevationMode == "off",
                        title = stringResource(R.string.settings_elevation_off),
                        subtitle = stringResource(R.string.settings_elevation_off_subtitle),
                        onSelect = {
                            scope.launch {
                                repo.setElevationMode("off")
                                runCatching { RootEngine.closeShell() }
                                runCatching { ShizukuEngine.disconnect() }
                                runCatching { NightzukuEngine.disconnect() }
                            }
                        }
                    )
                    ChoiceRow(
                        selected = settings.elevationMode == "shizuku",
                        title = stringResource(R.string.settings_elevation_shizuku),
                        subtitle = shizukuStatusLabel(shizukuStatus),
                        onSelect = {
                            scope.launch {
                                repo.setElevationMode("shizuku")
                                runCatching { RootEngine.closeShell() }
                                runCatching { NightzukuEngine.disconnect() }
                                ShizukuEngine.refresh()
                            }
                        }
                    )
                    ChoiceRow(
                        selected = settings.elevationMode == "nightzuku",
                        title = stringResource(R.string.settings_elevation_nightzuku),
                        subtitle = nightzukuStatusLabel(nightzukuStatus),
                        onSelect = {
                            scope.launch {
                                repo.setElevationMode("nightzuku")
                                runCatching { RootEngine.closeShell() }
                                runCatching { ShizukuEngine.disconnect() }
                                NightzukuEngine.refresh()
                            }
                        }
                    )
                    ChoiceRow(
                        selected = settings.elevationMode == "root",
                        title = stringResource(R.string.settings_elevation_root),
                        subtitle = rootStatusLabel(rootStatus),
                        onSelect = {
                            scope.launch {
                                repo.setElevationMode("root")
                                runCatching { ShizukuEngine.disconnect() }
                                runCatching { NightzukuEngine.disconnect() }
                                RootEngine.refresh()
                            }
                        }
                    )
                    Text(
                        stringResource(R.string.settings_elevation_dialog_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showElevationDialog = false }) { Text(stringResource(R.string.action_close)) }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    when (settings.elevationMode) {
                        "shizuku" -> {
                            if (shizukuStatus == ShizukuStatus.PermissionRequired) {
                                TextButton(
                                    enabled = activity != null,
                                    onClick = { activity?.let { ShizukuEngine.requestPermission(it) } }
                                ) { Text(stringResource(R.string.settings_elevation_request)) }
                            } else if (shizukuStatus != ShizukuStatus.Ready) {
                                TextButton(
                                    onClick = { scope.launch { ShizukuEngine.refresh() } }
                                ) { Text(stringResource(R.string.settings_elevation_recheck)) }
                            }
                        }
                        "nightzuku" -> {
                            if (nightzukuStatus == NightzukuStatus.PermissionRequired) {
                                TextButton(
                                    enabled = activity != null,
                                    onClick = { activity?.let { NightzukuEngine.requestPermission(it) } }
                                ) { Text(stringResource(R.string.settings_elevation_request)) }
                            } else if (nightzukuStatus != NightzukuStatus.Ready) {
                                TextButton(
                                    onClick = { scope.launch { NightzukuEngine.refresh() } }
                                ) { Text(stringResource(R.string.settings_elevation_recheck)) }
                            }
                        }
                        "root" -> {
                            TextButton(
                                onClick = { scope.launch { RootEngine.refresh() } }
                            ) { Text(stringResource(R.string.settings_elevation_recheck)) }
                        }
                    }
                }
            }
        )
    }
}


@Composable
private fun rootStatusLabel(status: RootStatus): String = when (status) {
    RootStatus.Available -> stringResource(R.string.settings_root_available)
    RootStatus.Denied -> stringResource(R.string.settings_root_denied)
    RootStatus.Unavailable -> stringResource(R.string.settings_root_none)
    RootStatus.Unknown -> stringResource(R.string.settings_status_checking)
}

@Composable
private fun shizukuStatusLabel(status: ShizukuStatus): String = when (status) {
    ShizukuStatus.Ready -> stringResource(R.string.settings_status_ready)
    ShizukuStatus.PermissionRequired -> stringResource(R.string.settings_status_permission_required)
    ShizukuStatus.NoBinder -> stringResource(R.string.settings_shizuku_not_running)
    ShizukuStatus.Unavailable -> stringResource(R.string.settings_status_unavailable)
}

@Composable
private fun nightzukuStatusLabel(status: NightzukuStatus): String = when (status) {
    NightzukuStatus.Ready -> stringResource(R.string.settings_status_ready)
    NightzukuStatus.PermissionRequired -> stringResource(R.string.settings_status_permission_required)
    NightzukuStatus.NotInstalled -> stringResource(R.string.settings_nightzuku_not_installed)
    NightzukuStatus.NotRunning -> stringResource(R.string.settings_nightzuku_not_running)
    NightzukuStatus.Unavailable -> stringResource(R.string.settings_status_unavailable)
}


@Composable
private fun StorageSection(
    safAutoFallback: Boolean,
    onSetSafAutoFallback: (Boolean) -> Unit,
    safGrants: Map<String, Uri>,
    volumes: List<AppVolume>,
    forcedSaf: Set<String>,
    onForgetGrant: (String) -> Unit,
    onSetForceSaf: (String, Boolean) -> Unit,
    onGrantPicked: (Uri, String) -> Unit
) {
    var grantTargetId by remember { mutableStateOf<String?>(null) }
    val treePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        val id = grantTargetId
        grantTargetId = null
        if (uri != null && id != null) onGrantPicked(uri, id)
    }
    fun labelFor(volumeId: String): String =
        volumes.firstOrNull { it.id == volumeId }?.label ?: volumeId
    fun iconFor(volumeId: String): AppSymbol {
        val volume = volumes.firstOrNull { it.id == volumeId }
        return when {
            volume == null -> AppSymbols.SdStorage
            volume.isPrimary -> AppSymbols.Smartphone
            volume.kind == VolumeKind.USB -> AppSymbols.Usb
            else -> AppSymbols.SdStorage
        }
    }
    val ungranted = volumes.filter { it.isRemovable && !safGrants.containsKey(it.id) }
    val grantRows = safGrants.toList()
    SectionHeader(stringResource(R.string.settings_section_access_mode))
    Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
        SegmentedListItem(
            onClick = {},
            shapes = ListItemDefaults.segmentedShapes(index = 0, count = 2),
            colors = ListItemDefaults.segmentedColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
            ),
            leadingContent = { Icon(AppSymbols.Storage, null) },
            supportingContent = {
                Text(stringResource(R.string.settings_storage_direct_note))
            }
        ) {
            Text(stringResource(R.string.settings_storage_native_access))
        }
        SettingSwitch(
            index = 1,
            count = 2,
            title = stringResource(R.string.settings_storage_auto_saf),
            subtitle = stringResource(R.string.settings_storage_auto_saf_subtitle),
            checked = safAutoFallback,
            onCheckedChange = onSetSafAutoFallback
        )
    }
    if (grantRows.isNotEmpty()) {
        SectionHeader(stringResource(R.string.settings_section_granted_folders))
        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            grantRows.forEachIndexed { index, (volumeId, _) ->
                SegmentedListItem(
                    onClick = {},
                    shapes = ListItemDefaults.segmentedShapes(index = index, count = grantRows.size),
                    colors = ListItemDefaults.segmentedColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    ),
                    leadingContent = { Icon(iconFor(volumeId), null) },
                    supportingContent = { Text(stringResource(R.string.settings_granted_note)) },
                    trailingContent = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(
                                checked = volumeId in forcedSaf,
                                onCheckedChange = { onSetForceSaf(volumeId, it) }
                            )
                            TextButton(onClick = { onForgetGrant(volumeId) }) { Text(stringResource(R.string.settings_forget)) }
                        }
                    }
                ) {
                    Text(labelFor(volumeId), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
    if (ungranted.isNotEmpty()) {
        SectionHeader(stringResource(R.string.settings_section_removable_drives))
        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            ungranted.forEachIndexed { index, volume ->
                SegmentedListItem(
                    onClick = {
                        grantTargetId = volume.id
                        treePicker.launch(null)
                    },
                    shapes = ListItemDefaults.segmentedShapes(index = index, count = ungranted.size),
                    colors = ListItemDefaults.segmentedColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    ),
                    leadingContent = { Icon(iconFor(volume.id), null) },
                    supportingContent = { Text(stringResource(R.string.settings_storage_ungranted_note)) },
                    trailingContent = {
                        TextButton(
                            onClick = {
                                grantTargetId = volume.id
                                treePicker.launch(null)
                            }
                        ) { Text(stringResource(R.string.settings_grant)) }
                    }
                ) {
                    Text(volume.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

