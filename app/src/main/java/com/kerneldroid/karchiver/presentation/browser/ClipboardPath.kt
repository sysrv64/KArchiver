package com.kerneldroid.karchiver.presentation.browser

internal fun formatClipboardPath(path: String, quote: Boolean): String =
    if (quote) "'" + path.replace("'", "'\\''") + "'" else path
