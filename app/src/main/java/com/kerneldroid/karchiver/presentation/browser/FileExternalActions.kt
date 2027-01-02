package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.Icon

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.pm.ResolveInfo
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import com.kerneldroid.karchiver.presentation.components.StableAlertDialog as AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.data.safeFileProviderUri
import com.kerneldroid.karchiver.data.ShareStaging
import com.kerneldroid.karchiver.data.canStageForExternal
import androidx.core.graphics.drawable.toBitmap
import androidx.core.net.toUri
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.elevation.isAndroidDataOrObbPath
import com.kerneldroid.karchiver.data.isOwnAppExternalDataPath
import com.kerneldroid.karchiver.data.FormatRegistry
import com.kerneldroid.karchiver.text.api.KArchiverTextRuntime
import com.kerneldroid.karchiver.text.api.TextAccessMode
import com.kerneldroid.karchiver.text.api.TextDocumentSource
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun OpenWithDialog(
    apps: List<ResolveInfo>,
    packageManager: android.content.pm.PackageManager,
    onDismiss: () -> Unit,
    onPick: (ResolveInfo) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.action_open_with), maxLines = 1) },
        text = {
            if (apps.isEmpty()) {
                Text(stringResource(R.string.browser_no_apps_open))
            } else {
                LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                    items(apps, key = { it.activityInfo.packageName + it.activityInfo.name }) { app ->
                        val fallbackLabel = remember(app) {
                            app.activityInfo.nonLocalizedLabel?.toString()
                                ?: app.activityInfo.name.substringAfterLast('.')
                        }
                        val label by produceState(initialValue = fallbackLabel, app) {
                            value = withContext(Dispatchers.IO) {
                                runCatching { app.loadLabel(packageManager).toString() }
                                    .getOrDefault(fallbackLabel)
                            }
                        }
                        val icon by produceState<ImageBitmap?>(initialValue = null, app) {
                            value = withContext(Dispatchers.IO) {
                                runCatching { app.loadIcon(packageManager).toBitmap().asImageBitmap() }
                                    .getOrNull()
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onPick(app) }
                                .padding(vertical = 8.dp)
                        ) {
                            Box(
                                modifier = Modifier.size(32.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                val iconBitmap = icon
                                if (iconBitmap != null) {
                                    Image(
                                        bitmap = iconBitmap,
                                        contentDescription = null,
                                        modifier = Modifier.size(32.dp)
                                    )
                                } else {
                                    Icon(
                                        AppSymbols.Android,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                            Text(
                                label,
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(start = 12.dp)
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}

suspend fun prepareFileForExternal(
    context: Context,
    file: File,
    stageFile: (suspend (File) -> Result<File>)? = null
): Result<File> = withContext(Dispatchers.IO) {
    if (!canStageForExternal(context, file)) {
        return@withContext Result.failure(SecurityException("Refusing to expose private app data"))
    }
    val path = file.absolutePath
    val restrictedAndroid = isAndroidDataOrObbPath(path) && !isOwnAppExternalDataPath(path)
    val directlyShareable = !restrictedAndroid &&
        runCatching { file.canRead() }.getOrDefault(false) &&
        runCatching {
            safeFileProviderUri(context, file)
        }.isSuccess
    if (directlyShareable) return@withContext Result.success(file)
    if (stageFile == null) return@withContext Result.failure(SecurityException("File requires external handoff staging"))
    val staged = stageFile(file).getOrElse { return@withContext Result.failure(it) }
    runCatching { safeFileProviderUri(context, staged) }.onFailure {
        if (staged != file) ShareStaging.discard(context.cacheDir, staged)
    }.map { staged }
}

suspend fun shareFiles(
    context: Context,
    files: List<File>,
    stageFile: suspend (File) -> Result<File>
): Result<Unit> {
    if (files.isEmpty()) return Result.failure(IllegalStateException("Nothing to share"))
    if (files.size == 1 && withContext(Dispatchers.IO) { files.first().isDirectory }) {
        return shareFiles(context, files)
    }
    val hasDir = withContext(Dispatchers.IO) { files.any { it.isDirectory } }
    if (hasDir) return Result.failure(IllegalStateException("Cannot share folders"))
    val resolved = ArrayList<File>(files.size)
    val newlyStaged = ArrayList<File>()
    var handedOff = false
    try {
        for (file in files) {
            val prepared = prepareFileForExternal(context, file, stageFile)
            val staged = prepared.getOrElse { return Result.failure(it) }
            resolved.add(staged)
            if (file != staged) newlyStaged.add(staged)
        }
        return shareFiles(context, resolved).also { handedOff = it.isSuccess }
    } finally {
        if (!handedOff) withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
            newlyStaged.forEach { ShareStaging.discard(context.cacheDir, it) }
        }
    }
}

fun shareFiles(context: Context, files: List<File>): Result<Unit> = runCatching {
    if (files.isEmpty()) error("Nothing to share")
    if (files.size == 1 && files.first().isDirectory) {
        val intent = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, files.first().absolutePath)
        context.startActivity(Intent.createChooser(intent, context.getString(R.string.action_share)))
        return@runCatching
    }
    if (files.any { it.isDirectory }) error("Cannot share folders")
    if (files.size == 1) {
        val uri = safeFileProviderUri(context, files.first())
        val intent = Intent(Intent.ACTION_SEND)
            .setType(context.contentResolver.getType(uri) ?: "*/*")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .apply { clipData = ClipData.newRawUri(files.first().name, uri) }
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(intent, context.getString(R.string.action_share)))
        return@runCatching
    }
    val uris = ArrayList(files.map {
        safeFileProviderUri(context, it)
    })
    val intent = Intent(Intent.ACTION_SEND_MULTIPLE)
        .setType("*/*")
        .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        .apply {
            clipData = ClipData.newRawUri(files.first().name, uris.first()).also { clip ->
                uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
            }
        }
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(intent, context.getString(R.string.action_share)))
}

fun copyPath(context: Context, file: File, quote: Boolean = false) = copyPaths(context, listOf(file), quote)

fun copyPaths(context: Context, files: List<File>, quote: Boolean = false) {
    val clipboard = context.getSystemService(ClipboardManager::class.java)
    clipboard?.setPrimaryClip(ClipData.newPlainText("paths", joinPaths(files, quote)))
}

internal fun joinPaths(files: List<File>, quote: Boolean): String =
    files.joinToString(" ") { formatClipboardPath(it.absolutePath, quote) }

internal fun ResolveInfo.isKArchiverText(context: Context): Boolean =
    activityInfo.packageName == context.packageName &&
        (activityInfo.name == "com.kerneldroid.karchiver.text.ui.ExternalTextOpenActivity" ||
            activityInfo.name == "com.kerneldroid.karchiver.text.ui.KArchiverTextActivity")

internal suspend fun queryArchiveOpenWith(context: Context, entryPath: String): List<ResolveInfo> {
    // Handler discovery has no file or grant. Use the same provider scheme
    // without creating or exposing a general-cache placeholder.
    val name = entryPath.substringAfterLast('/')
    if (name.isBlank() || name == "." || name == "..") return emptyList()
    val uri = Uri.Builder().scheme("content").authority("${context.packageName}.provider")
        .appendPath("share_out").appendPath("chooser").appendPath(name).build()
    return withContext(Dispatchers.IO) {
        queryOpenWithUri(context, File(name), FormatRegistry.forExtension(File(name).extension).mime, uri, inspectFile = false)
    }
}

suspend fun queryOpenWith(
    context: Context,
    file: File,
    mime: String,
    stageFile: (suspend (File) -> Result<File>)? = null
): List<ResolveInfo> =
    withContext(Dispatchers.IO) {
        val target = if (stageFile != null) {
            prepareFileForExternal(context, file, stageFile).getOrNull() ?: return@withContext emptyList()
        } else {
            file
        }
        val uri = runCatching {
            safeFileProviderUri(context, target)
        }.getOrNull() ?: return@withContext emptyList()
        queryOpenWithUri(context, target, mime, uri)
    }

private fun queryOpenWithUri(
    context: Context, target: File, mime: String, uri: Uri, inspectFile: Boolean = true
): List<ResolveInfo> {
    val pm = context.packageManager
    fun query(type: String) = pm.queryIntentActivities(
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, type)
            .addCategory(Intent.CATEGORY_DEFAULT),
        0
    )
    val found = query(mime).ifEmpty { query("*/*") }
    val textAlias = "com.kerneldroid.karchiver.text.ui.ExternalTextOpenActivity"
    val textActivity = "com.kerneldroid.karchiver.text.ui.KArchiverTextActivity"
    val filtered = found.filter {
        it.activityInfo.packageName != context.packageName ||
            it.activityInfo.name == textAlias ||
            it.activityInfo.name == textActivity
    }.toMutableList()
    val offerTextEditor = FormatRegistry.isTextFile(target.name) ||
        target.extension.equals("svg", ignoreCase = true) ||
        (inspectFile && FormatRegistry.isUnrecognizedFile(target.name) &&
            FormatRegistry.isPlainTextFileCandidate(target, maxBytes = Long.MAX_VALUE))
    if (offerTextEditor &&
        filtered.none { it.activityInfo.packageName == context.packageName }
    ) {
        val ownText = query("text/plain").firstOrNull {
            it.activityInfo.packageName == context.packageName &&
                (it.activityInfo.name == textAlias || it.activityInfo.name == textActivity)
        }
        if (ownText != null) filtered.add(0, ownText)
    }
    return filtered.distinctBy { it.activityInfo.packageName + "/" + it.activityInfo.name }
}

fun launchOpenWith(
    context: Context,
    file: File,
    mime: String,
    app: ResolveInfo,
    originalFile: File? = null
): Result<Unit> =
    runCatching {
        if (app.activityInfo.packageName == context.packageName &&
            (app.activityInfo.name == "com.kerneldroid.karchiver.text.ui.ExternalTextOpenActivity" ||
                app.activityInfo.name == "com.kerneldroid.karchiver.text.ui.KArchiverTextActivity")
        ) {
            val directFile = originalFile ?: file
            val intent = KArchiverTextRuntime.createLaunchIntent(
                context,
                TextDocumentSource.LocalFile(directFile.absolutePath, TextAccessMode.LOCAL_WRITABLE)
            ).apply {
                if (context !is android.app.Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(intent)
            return@runCatching
        }
        if (needsInstallPermission(context, file, mime, app)) {
            val settings = Intent(
                android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                "package:${context.packageName}".toUri()
            )
            if (context !is android.app.Activity) settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(settings)
            return@runCatching
        }
        val uri = safeFileProviderUri(context, file)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .setClassName(app.activityInfo.packageName, app.activityInfo.name)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (context !is android.app.Activity) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

private fun needsInstallPermission(context: Context, file: File, mime: String, app: ResolveInfo): Boolean {
    val isApk = mime == "application/vnd.android.package-archive" ||
        file.extension.equals("apk", ignoreCase = true)
    if (!isApk || app.activityInfo.packageName == context.packageName) return false
    val system = (app.activityInfo.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
    return system && !context.packageManager.canRequestPackageInstalls()
}
