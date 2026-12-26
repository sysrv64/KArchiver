package com.kerneldroid.karchiver.presentation.processes

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.kerneldroid.karchiver.data.lowspace.PendingLowSpaceJob
import com.kerneldroid.karchiver.data.lowspace.QuarantinedLowSpaceJob

@Composable
fun ProcessesScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    barLifted: Boolean = false,
    onOpenMoltRecovery: (PendingLowSpaceJob) -> Unit = {},
    onOpenSavedMoltRecovery: (QuarantinedLowSpaceJob) -> Unit = {},
) = LiveProcesses(onBack, barLifted, modifier, onOpenMoltRecovery = onOpenMoltRecovery,
    onOpenSavedMoltRecovery = onOpenSavedMoltRecovery)
