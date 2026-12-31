package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.isolation.IsolatedInspectionException
import java.io.IOException
import java.nio.file.AccessDeniedException

/** Only classify explicit denials, not every failure to open an archive. */
private val nativeAccessDenied = Regex(
    """(?:^|: )(?:Permission denied \(os error 13\)|Operation not permitted \(os error 1\))$""",
    RegexOption.IGNORE_CASE
)

internal fun isArchiveAccessDenied(error: Throwable): Boolean {
    // Worker outcomes describe inspection, not storage authorization.
    if (error is IsolatedInspectionException) return false
    if (error is AccessDeniedException || error is SecurityException) return true
    if (error !is IOException) return false
    val message = error.message.orEmpty()
    return message.equals("Permission denied", ignoreCase = true) ||
        message.equals("Operation not permitted", ignoreCase = true) ||
        nativeAccessDenied.containsMatchIn(message)
}
