package com.kerneldroid.karchiver.presentation.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.isolation.ArchiveInspectionStatus
import com.kerneldroid.karchiver.data.isolation.IsolatedInspectionException

enum class PasswordErrorKind {
    NONE,
    REQUIRED,
    WRONG,
}

fun classifyPasswordError(error: Throwable?): PasswordErrorKind {
    if (error is IsolatedInspectionException) return when (error.status) {
        ArchiveInspectionStatus.PASSWORD_REQUIRED -> PasswordErrorKind.REQUIRED
        ArchiveInspectionStatus.WRONG_PASSWORD -> PasswordErrorKind.WRONG
        else -> PasswordErrorKind.NONE
    }
    val msg = error?.message ?: return PasswordErrorKind.NONE
    return classifyPasswordMessage(msg)
}

fun classifyPasswordMessage(message: String?): PasswordErrorKind {
    if (message.isNullOrBlank()) return PasswordErrorKind.NONE
    val lower = message.lowercase()
    return when {
        lower.contains("wrong password") ||
            lower.contains("incorrect password") ||
            lower.contains("invalid password") ||
            lower.contains("bad password") -> PasswordErrorKind.WRONG
        lower.contains("password required") ||
            lower.contains("need password") ||
            lower.contains("requires a password") ||
            lower.contains("header is encrypted") -> PasswordErrorKind.REQUIRED
        else -> PasswordErrorKind.NONE
    }
}

object NormalDotPasswordTransformation : VisualTransformation {
    // Keep the field’s font size so entering the first character preserves its line metrics.
    private const val DOT = '\u00b7'
    private val dotStyle = SpanStyle(letterSpacing = 1.5.sp)

    override fun filter(text: AnnotatedString): TransformedText {
        val masked = buildAnnotatedString {
            withStyle(dotStyle) {
                append(DOT.toString().repeat(text.text.length))
            }
        }
        return TransformedText(masked, OffsetMapping.Identity)
    }
}

@Composable
fun KArchiverPasswordField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    isError: Boolean = false,
    errorText: String? = null,
    imeAction: ImeAction = ImeAction.Done,
    onDone: (() -> Unit)? = null,
) {
    SecureWindowEffect()
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label ?: stringResource(R.string.word_password)) },
        singleLine = true,
        shape = RoundedCornerShape(16.dp),
        isError = isError,
        supportingText = if (!errorText.isNullOrEmpty()) {
            {
                Text(
                    text = errorText,
                    color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            null
        },
        visualTransformation = if (visible) VisualTransformation.None else NormalDotPasswordTransformation,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Password,
            autoCorrectEnabled = false,
            imeAction = imeAction,
        ),
        keyboardActions = KeyboardActions(
            onDone = { onDone?.invoke() }
        ),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }) {
                Icon(
                    imageVector = if (visible) AppSymbols.VisibilityOff else AppSymbols.Visibility,
                    contentDescription = if (visible) {
                        stringResource(R.string.browser_hide_password)
                    } else {
                        stringResource(R.string.browser_show_password)
                    }
                )
            }
        },
        modifier = modifier.fillMaxWidth()
    )
}
