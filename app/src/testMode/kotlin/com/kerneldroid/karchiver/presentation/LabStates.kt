package com.kerneldroid.karchiver.presentation

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.*
import com.kerneldroid.karchiver.data.elevation.ElevatedScopes
import com.kerneldroid.karchiver.data.space.SpaceCheckRequest
import com.kerneldroid.karchiver.data.space.SpaceCheckResult
import com.kerneldroid.karchiver.presentation.browser.*
import com.kerneldroid.karchiver.presentation.components.CreateKind
import com.kerneldroid.karchiver.presentation.components.CreateNameDialog
import com.kerneldroid.karchiver.presentation.settings.SettingsCategory
import java.io.File
import kotlinx.coroutines.delay

private enum class Preview { CREATE, RENAME, VERIFY, FIT, SHORT, STALE }

@Composable
internal fun LabStates(navigate: (String) -> Unit) {
    var preview by remember { mutableStateOf<Preview?>(null) }
    var failure by remember { mutableIntStateOf(0) }
    val errors = listOf("SCOPE_DISABLED", "ENOENT", "EACCES", "EPERM", "ENOTDIR", "EIO")
    val issue = remember(failure) {
        val blocked = failure == 0
        classifyDirectoryAccessIssue(
            if (blocked) "/sdcard/Android/data/example" else "/sdcard/Test",
            DirectoryOsProbe(false, false, errnoName = if (blocked) "ENOENT" else errors[failure]),
            if (blocked) "nightzuku" else "off", ElevatedScopes(androidData = false), 2000, true, false
        )
    }
    val close = { preview = null }
    Text(stringResource(R.string.lab_preview_info))
    LabButton(stringResource(R.string.action_batch_rename)) { preview = Preview.RENAME }
    LabButton(stringResource(R.string.browser_new_folder)) { preview = Preview.CREATE }
    LabButton(stringResource(R.string.browser_verifying_archive)) { preview = Preview.VERIFY }
    for (state in listOf(Preview.FIT, Preview.SHORT, Preview.STALE)) {
        LabButton("Bridge · ${state.name}") { preview = state }
    }
    LabButton("↻  ${errors[failure]}") { failure = (failure + 1) % errors.size }
    CompositionLocalProvider(LocalOpenElevation provides { key: String ->
        navigate("${SettingsCategory.ELEVATION.route}?highlightKey=$key")
    }) {
        AccessBlockedState(issue, Modifier.fillMaxWidth(), inlineInList = true)
    }
    when (val stage = preview) {
        Preview.CREATE -> CreateNameDialog(
            kind = CreateKind.FOLDER, existingNames = setOf("Documents", "Download"),
            onConfirm = { close() }, onDismiss = close
        )
        Preview.RENAME -> {
            val items = remember {
                List(8) {
                    val name = "Photo-${it + 1}.png"
                    FileItem(File("/fixture", name), name, false, "png", 1024L, 1700000000000L)
                }
            }
            BatchRenameDialog(items, items.map { it.name }.toSet(), { close() }, close)
        }
        Preview.VERIFY -> VerifyPreview(close)
        Preview.FIT, Preview.SHORT, Preview.STALE -> {
            val request = remember { SpaceCheckRequest(File("/fixture/Sample.zip"), File("/fixture/Output"), emptyList()) }
            SpaceCheckDialog(request, close, close) {
                delay(650)
                if (stage == Preview.STALE) SpaceCheckResult.Unavailable(SpaceCheckResult.Reason.STALE)
                else {
                    val required = 67112960L
                    val available = if (stage == Preview.FIT) 68157440L else 67108864L
                    SpaceCheckResult.Estimate(required, 0L, available, (required - available).coerceAtLeast(0L)) { available }
                }
            }
        }
        null -> Unit
    }
}

@Composable
private fun VerifyPreview(close: () -> Unit) {
    var stage by remember { mutableIntStateOf(0) }
    var sample by remember { mutableStateOf("") }
    val state = when (stage) {
        1 -> VerifyUiState(error = R.string.browser_password_required)
        2 -> VerifyUiState(error = R.string.browser_wrong_password)
        3 -> VerifyUiState(report = TestReport(8, 1024, listOf(TestFailure("photo.png", "CRC")), false))
        4 -> VerifyUiState(report = TestReport(8, 1024, emptyList(), false))
        else -> VerifyUiState(isLoading = true)
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Test Mode · ${stage + 1}/5") },
        text = {
            VerifyDialogBody(state, stage == 0, sample, { sample = it }, { sample = ""; stage = 2 })
        },
        confirmButton = {
            TextButton(onClick = { stage = (stage + 1) % 5; sample = "" }) {
                Text(stringResource(R.string.lab_step))
            }
        },
        dismissButton = { TextButton(onClick = close) { Text(stringResource(android.R.string.cancel)) } }
    )
}
