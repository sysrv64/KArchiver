package com.kerneldroid.karchiver.presentation.processes

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.kerneldroid.karchiver.data.lowspace.PendingLowSpaceJob
import com.kerneldroid.karchiver.data.lowspace.QuarantinedLowSpaceJob
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.kerneldroid.karchiver.R
import kotlinx.coroutines.delay

@Composable
fun ProcessesScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    barLifted: Boolean = false,
    onOpenMoltRecovery: (PendingLowSpaceJob) -> Unit = {},
    onOpenSavedMoltRecovery: (QuarantinedLowSpaceJob) -> Unit = {},
) {
    var scenario by rememberSaveable { mutableStateOf(Scenario.MIXED) }
    var count by rememberSaveable { mutableStateOf(7) }
    var interval by rememberSaveable { mutableStateOf(500L) }
    var live by rememberSaveable { mutableStateOf(false) }
    var controls by remember { mutableStateOf(false) }
    var simulation by remember { mutableStateOf(ProcessSimulation(scenario, count)) }
    var rows by remember { mutableStateOf(simulation.tasks) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, simulation, interval, controls, live, rows.any { it.isActive }) {
        if (controls || live || interval == 0L || rows.none { it.isActive }) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(interval)
                simulation.tick()
                rows = simulation.tasks
            }
        }
    }
    val actions: @Composable () -> Unit = {
        TextButton(onClick = { controls = true }) {
            Text(stringResource(if (live) R.string.lab_live else R.string.lab_test))
        }
    }
    if (live) {
        LiveProcesses(onBack, barLifted, modifier, actions, onOpenMoltRecovery, onOpenSavedMoltRecovery)
    } else {
        ProcessesContent(
            onBack, barLifted, modifier, rows,
            onCancel = { simulation.cancel(it); rows = simulation.tasks },
            onRemove = { simulation.remove(it); rows = simulation.tasks },
            onClear = { simulation.clearFinished(); rows = simulation.tasks },
            actions = actions
        )
    }
    if (!controls) return
    fun reset() {
        simulation = ProcessSimulation(scenario, count)
        rows = simulation.tasks
    }
    var budget by rememberSaveable { mutableStateOf(64) }
    val plan = remember(budget) { budgetProbe(budget * 1_048_576L) }
    AlertDialog(
        onDismissRequest = { controls = false },
        title = { Text(stringResource(R.string.lab_test)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(if (live) R.string.lab_real_warning else R.string.lab_info))
                if (!live) {
                    TextButton(onClick = {
                        scenario = Scenario.entries[(scenario.ordinal + 1) % Scenario.entries.size]
                        reset()
                    }) { Text(stringResource(R.string.lab_scenario, scenario.name)) }
                    TextButton(onClick = {
                        count = when (count) { 7 -> 25; 25 -> 100; else -> 7 }
                        reset()
                    }) { Text(stringResource(R.string.lab_count, count)) }
                    TextButton(onClick = {
                        interval = when (interval) { 500L -> 100L; 100L -> 0L; else -> 500L }
                    }) { Text(stringResource(R.string.lab_interval, interval)) }
                    TextButton(onClick = { simulation.tick(); rows = simulation.tasks; controls = false }) {
                        Text(stringResource(R.string.lab_step))
                    }
                    TextButton(onClick = { simulation.failRunning(); rows = simulation.tasks; controls = false }) {
                        Text(stringResource(R.string.lab_fail))
                    }
                    TextButton(onClick = { simulation.resume(); rows = simulation.tasks; controls = false }) {
                        Text(stringResource(R.string.lab_resume))
                    }
                    TextButton(onClick = { reset(); controls = false }) { Text(stringResource(R.string.lab_reset)) }
                    TextButton(onClick = { budget = if (budget == 64) 65 else 64 }) {
                        Text(stringResource(R.string.lab_probe, budget, plan.route.name, plan.primaryAll?.shortfall ?: 0L))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { controls = false }) { Text(stringResource(android.R.string.ok)) }
        },
        dismissButton = {
            TextButton(onClick = { live = !live; controls = false }) {
                Text(stringResource(if (live) R.string.lab_test else R.string.lab_switch_live))
            }
        }
    )
}
