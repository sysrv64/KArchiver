package com.kerneldroid.karchiver.presentation.components

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow

/** Keep IME selection and composition when the owner echoes a change. A delayed
 * echo must not replace a newer edit that is already present in the field. */
internal class ControlledTextInput(initial: String) {
    val field = TextFieldState(initial)
    private var model = initial
    private var sent = initial

    fun accept(value: String) {
        if (value == model) return
        model = value
        if (value == sent) return
        sent = value
        if (field.text.toString() != value) field.setTextAndPlaceCursorAtEnd(value)
    }

    fun flush(onChange: (String) -> Unit) {
        val text = field.text.toString()
        if (text == sent) return
        sent = text
        onChange(text)
    }

    fun clear() {
        model = ""
        sent = ""
        field.setTextAndPlaceCursorAtEnd("")
    }
}

@Composable
internal fun rememberControlledInput(value: String, onChange: (String) -> Unit): ControlledTextInput {
    // A password must never enter rememberSaveable or the activity's saved state.
    val input = remember { ControlledTextInput(value) }
    val latestChange by rememberUpdatedState(onChange)
    SideEffect { input.accept(value) }
    LaunchedEffect(input) {
        snapshotFlow { input.field.text }.collect { input.flush(latestChange) }
    }
    DisposableEffect(input) { onDispose(input::clear) }
    return input
}
