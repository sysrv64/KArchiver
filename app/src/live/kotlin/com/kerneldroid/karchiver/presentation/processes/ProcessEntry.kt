package com.kerneldroid.karchiver.presentation.processes

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
fun ProcessesScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    barLifted: Boolean = false
) = LiveProcesses(onBack, barLifted, modifier)
