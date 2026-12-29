package com.kerneldroid.karchiver.presentation.settings

import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.AppSymbol
import com.kerneldroid.karchiver.presentation.components.Icon

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import com.kerneldroid.karchiver.presentation.components.StableAlertDialog as AlertDialog
import com.kerneldroid.karchiver.presentation.components.StableDialogScrollColumn
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.AppSettings
import com.kerneldroid.karchiver.data.findActivity
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.elevation.RootEngine
import com.kerneldroid.karchiver.data.elevation.RootStatus
import com.kerneldroid.karchiver.data.elevation.ShizukuEngine
import com.kerneldroid.karchiver.data.elevation.NightzukuEngine
import com.kerneldroid.karchiver.data.elevation.NightzukuEngine.NightzukuStatus
import com.kerneldroid.karchiver.data.elevation.ShizukuEngine.ShizukuStatus
import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.data.storage.VolumeKind
import com.kerneldroid.karchiver.presentation.components.SectionHeader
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

    showBack: Boolean = true
) {
    SettingsScaffold(stringResource(R.string.settings_category_storage), onBack, barLifted, showBack = showBack) {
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

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun elevationHighlight(active: Boolean): Modifier {
    if (!active) return Modifier
    val requester = remember { BringIntoViewRequester() }
    val alpha = remember { androidx.compose.animation.core.Animatable(0f) }
    val color = MaterialTheme.colorScheme.primary
    LaunchedEffect(requester) {
        androidx.compose.runtime.withFrameNanos { }
        requester.bringIntoView()
        repeat(2) {
            alpha.animateTo(0.22f, androidx.compose.animation.core.tween(180))
            alpha.animateTo(0f, androidx.compose.animation.core.tween(500))
        }
    }
    return Modifier.bringIntoViewRequester(requester).drawWithContent {
        drawContent()
        drawRoundRect(color.copy(alpha = alpha.value), cornerRadius = androidx.compose.ui.geometry.CornerRadius(12.dp.toPx()))
    }
}

@Composable
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
fun SettingsElevationScreen(
    settings: AppSettings,
    repo: SettingsRepository,
    onBack: () -> Unit,
    barLifted: Boolean = false,

    showBack: Boolean = true,
    highlightKey: String? = null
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
            RootEngine.refreshIfRunning()
        }
    }

    DisposableEffect(lifecycleOwner, settings.elevationMode) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch {
                    when (settings.elevationMode) {
                        "nightzuku" -> NightzukuEngine.refresh()
                        "shizuku" -> ShizukuEngine.refresh()
                        "root" -> RootEngine.refreshIfRunning()
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    SettingsScaffold(stringResource(R.string.settings_category_elevation), onBack, barLifted, showBack = showBack) {
        SectionHeader(stringResource(R.string.settings_section_privileged_access))
        val needsPermissionRequest =
            (settings.elevationMode == "nightzuku" && nightzukuStatus == NightzukuStatus.PermissionRequired) ||
                (settings.elevationMode == "shizuku" && shizukuStatus == ShizukuStatus.PermissionRequired)
        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            SegmentedListItem(
                modifier = elevationHighlight(highlightKey == "backend"),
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
                    count = 4,
                    modifier = elevationHighlight(highlightKey == "androidData"),
                    title = stringResource(R.string.settings_scope_android_data),
                    subtitle = stringResource(R.string.settings_scope_android_data_subtitle),
                    checked = settings.elevatedAndroidData,
                    onCheckedChange = { scope.launch { repo.setElevatedAndroidData(it) } }
                )
                SettingSwitch(
                    index = 1,
                    count = 4,
                    modifier = elevationHighlight(highlightKey == "systemPaths"),
                    title = stringResource(R.string.settings_scope_system_paths),
                    subtitle = stringResource(R.string.settings_scope_system_paths_subtitle),
                    checked = settings.elevatedSystemPaths,
                    onCheckedChange = { scope.launch { repo.setElevatedSystemPaths(it) } }
                )
                SettingSwitch(
                    index = 2,
                    count = 4,
                    title = stringResource(R.string.settings_scope_write_access),
                    subtitle = stringResource(R.string.settings_scope_write_access_subtitle),
                    checked = settings.elevatedWriteAccess,
                    onCheckedChange = { scope.launch { repo.setElevatedWriteAccess(it) } }
                )
                SettingSwitch(
                    index = 3,
                    count = 4,
                    modifier = elevationHighlight(highlightKey == "excludeFromSearch"),
                    title = stringResource(R.string.settings_scope_exclude_search),
                    subtitle = stringResource(R.string.settings_scope_exclude_search_subtitle),
                    checked = settings.elevatedExcludeFromSearch,
                    onCheckedChange = { scope.launch { repo.setElevatedExcludeFromSearch(it) } }
                )
            }
        }
    }
    if (showElevationDialog) {
        AlertDialog(
            stableWidth = true,
            stableHeight = 448.dp,
            onDismissRequest = { showElevationDialog = false },
            icon = { Icon(AppSymbols.Security, null) },
            title = { Text(stringResource(R.string.settings_category_elevation)) },
            text = {
                StableDialogScrollColumn(preferredHeight = 300.dp, spacing = 4.dp) {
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
    RootStatus.Unknown -> stringResource(R.string.settings_root_not_checked)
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
    NightzukuStatus.UserServiceDisabled -> stringResource(R.string.settings_nightzuku_user_service_disabled)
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

