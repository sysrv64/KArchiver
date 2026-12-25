package com.kerneldroid.karchiver.presentation

import androidx.compose.runtime.Composable
import java.io.File

internal fun buildRecentRoots(roots: List<File>) = roots

@Composable
fun KArchiverRoot(incomingFile: File? = null, onIncomingHandled: () -> Unit = {}) {
    AppShell(incomingFile, onIncomingHandled)
}
