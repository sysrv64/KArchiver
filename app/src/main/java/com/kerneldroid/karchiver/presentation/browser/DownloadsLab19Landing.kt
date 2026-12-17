// SPDX-License-Identifier: GPL-3.0-only
package com.kerneldroid.karchiver.presentation.browser

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.R

/** Only shown by an explicit split-package debug build on Android 9+. */
@Composable
internal fun DownloadsLab19Landing(onOpen: () -> Unit, onBrowser: () -> Unit) {
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.downloads_lab19_title), style = MaterialTheme.typography.headlineLarge)
            Text(stringResource(R.string.downloads_lab19_notice), style = MaterialTheme.typography.bodyLarge)
            Button(onClick = onOpen, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.downloads_lab19_open))
            }
            OutlinedButton(onClick = onBrowser, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.downloads_lab19_browser))
            }
        }
    }
}
